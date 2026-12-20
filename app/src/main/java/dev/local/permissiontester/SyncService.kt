package dev.local.permissiontester

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var syncJob: Job? = null
    private var micJob: Job? = null
    private var micSessionToken: String? = null
    private var micWakeLock: PowerManager.WakeLock? = null
    private var commandJob: Job? = null
    private var commandSessionToken: String? = null
    private var commandWakeLock: PowerManager.WakeLock? = null
    private var commandWifiLock: WifiManager.WifiLock? = null
    private var stopJob: Job? = null
    private var activeFgsType: Int = 0
    @Volatile
    private var forceNextSync: Boolean = false
    private val wakeSignal = Channel<Boolean>(Channel.CONFLATED)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val saved = PairingStore.load(this@SyncService)
                PairingStore.clear(this@SyncService)
                SyncJobService.cancel(this)
                stopCommandListener()
                stopMicStreaming()
                syncJob?.cancel()
                stopJob?.cancel()
                if (saved != null) {
                    stopJob = scope.launch(Dispatchers.IO) {
                        runCatching { sendSnapshot(saved.pairing, emptyList(), stop = true) }
                        withContext(Dispatchers.Main) {
                            if (PairingStore.load(this@SyncService) == null) stopSelfAndCleanup()
                        }
                    }
                } else {
                    stopSelfAndCleanup()
                }
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                stopJob?.cancel()
                stopJob = null
                val saved = PairingStore.load(this)
                if (saved == null) {
                    stopSelfAndCleanup()
                    return START_NOT_STICKY
                }
                ensureForeground(saved.pairing.host, saved.prefs.mic, saved.prefs.location, saved.prefs.camera)
                ensureLoopRunning()
                wakeSignal.trySend(true)
                return START_STICKY
            }
            else -> {
                stopJob?.cancel()
                stopJob = null
                val saved = PairingStore.load(this)
                if (saved == null) {
                    stopSelfAndCleanup()
                    return START_NOT_STICKY
                }
                ensureForeground(saved.pairing.host, saved.prefs.mic, saved.prefs.location, saved.prefs.camera)
                registerConnectivity()
                SyncJobService.schedule(this)
                ensureLoopRunning()
                wakeSignal.trySend(true)
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (PairingStore.load(this) != null) {
            val restartIntent = Intent(this, BootReceiver::class.java)
                .setAction(BootReceiver.ACTION_RESTART_SYNC)
            val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getBroadcast(this, 1002, restartIntent, flags)
            val am = getSystemService(AlarmManager::class.java)
            am?.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000L, pi)
            SyncJobService.schedule(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun stopSelfAndCleanup() {
        isRunning = false
        activeFgsType = 0
        stopCommandListener()
        stopMicStreaming()
        LocationTracker.stop(this)
        unregisterConnectivity()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureForeground(
        host: String,
        includeMic: Boolean = false,
        includeLocation: Boolean = false,
        includeCamera: Boolean = false
    ) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Permanent Connection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the approved permanent connection active when online."
            }
            nm.createNotificationChannel(channel)
        }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Permission Tester connected")
            .setContentText("Syncing approved resources with $host when online")
            .setSmallIcon(R.drawable.check)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val micGranted = checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val locGranted = checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val camGranted = checkSelfPermission(CAMERA) == PackageManager.PERMISSION_GRANTED
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (includeMic && micGranted) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (includeLocation && locGranted) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (includeCamera && camGranted) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            // Avoid downgrading or redundantly restarting foreground if all requested types are already active.
            if (activeFgsType != 0 && (activeFgsType and fgsType) == fgsType) return
            try {
                startForeground(NOTIF_ID, notification, fgsType)
                activeFgsType = fgsType
            } catch (_: SecurityException) {
                val fallbackType = if (includeLocation && locGranted) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                }
                if (activeFgsType != 0 && (activeFgsType and fallbackType) == fallbackType) return
                try {
                    startForeground(NOTIF_ID, notification, fallbackType)
                    activeFgsType = fallbackType
                } catch (_: SecurityException) {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    activeFgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val locGranted = checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (includeLocation && locGranted) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            if (activeFgsType != 0 && (activeFgsType and fgsType) == fgsType) return
            try {
                startForeground(NOTIF_ID, notification, fgsType)
                activeFgsType = fgsType
            } catch (_: SecurityException) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                activeFgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            startForeground(NOTIF_ID, notification)
            activeFgsType = -1
        }
    }

    private fun registerConnectivity() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                wakeSignal.trySend(true)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    wakeSignal.trySend(true)
                }
            }

            override fun onLost(network: Network) {
                wakeSignal.trySend(false)
            }
        }
        networkCallback = callback
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, callback)
            }
        }
    }

    private fun unregisterConnectivity() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun ensureMicStreaming(saved: SavedConnection) {
        if (micJob?.isActive == true && micSessionToken == saved.pairing.token) return
        stopMicStreaming()
        micSessionToken = saved.pairing.token
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PermissionTester::MicStream")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        micWakeLock = wl
        micJob = scope.launch(Dispatchers.IO) {
            val keyBytes = decodeKey(saved.pairing)
            val audioQueue = Channel<Pair<ShortArray, Long>>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val senderJob = launch(Dispatchers.IO) {
                for ((samples, capturedAt) in audioQueue) {
                    val current = PairingStore.load(this@SyncService)
                    if (current == null || current.pairing.token != saved.pairing.token || !current.prefs.mic || !isOnline()) {
                        continue
                    }
                    // Allow minor mobile stalls without dropping speech; discard only truly stale chunks.
                    if (System.currentTimeMillis() - capturedAt > 3_500L) {
                        continue
                    }
                    val packet = packAudioPacket(samples, samples.size, AUDIO_SAMPLE_RATE, keyBytes, ::encode, capturedAt)
                    var code = try {
                        sendAudioPacket(saved.pairing, packet)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        0
                    }
                    if ((code == 0 || code >= 500) && System.currentTimeMillis() - capturedAt <= 2_500L) {
                        delay(100L)
                        val retryState = PairingStore.load(this@SyncService)
                        if (retryState != null && retryState.pairing.token == saved.pairing.token && retryState.prefs.mic && isOnline()) {
                            code = try {
                                sendAudioPacket(saved.pairing, packet)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                0
                            }
                        }
                    }
                    if (code == 401 || code == 403) {
                        PairingStore.clear(this@SyncService)
                        withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                        throw CancellationException("Session rejected")
                    }
                }
            }
            try {
                while (true) {
                    val current = PairingStore.load(this@SyncService)
                    if (current == null || current.pairing.token != saved.pairing.token || !current.prefs.mic || !isOnline()) {
                        break
                    }
                    if (WebRtcMic.isActive) {
                        delay(500L)
                        continue
                    }
                    MicCapture.stream(
                        context = this@SyncService,
                        shouldContinue = {
                            val latest = PairingStore.load(this@SyncService)
                            latest != null && latest.pairing.token == saved.pairing.token &&
                                latest.prefs.mic && isOnline() && !WebRtcMic.isActive
                        },
                        onChunk = { samples, count ->
                            audioQueue.trySend(samples.copyOf(count) to System.currentTimeMillis())
                        }
                    )
                    delay(2_000L)
                }
            } finally {
                audioQueue.close()
                senderJob.cancel()
                runCatching { if (wl?.isHeld == true) wl.release() }
                if (micWakeLock === wl) micWakeLock = null
            }
        }
    }

    private fun stopMicStreaming() {
        WebRtcMic.stop()
        micJob?.cancel()
        micJob = null
        micSessionToken = null
        runCatching {
            if (micWakeLock?.isHeld == true) micWakeLock?.release()
        }
        micWakeLock = null
    }

    private fun decryptCommand(rawData: String, keyBytes: ByteArray): JSONObject? = runCatching {
        val packet = JSONObject(rawData)
        val iv = android.util.Base64.decode(packet.getString("iv"), android.util.Base64.URL_SAFE)
        val cipherBytes = android.util.Base64.decode(packet.getString("data"), android.util.Base64.URL_SAFE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        JSONObject(cipher.doFinal(cipherBytes).toString(Charsets.UTF_8))
    }.getOrNull()

    private suspend fun <T> withCommandWakeLock(tag: String, block: suspend () -> T): T {
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PermissionTester::$tag")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(30_000L) }
        }
        return try {
            block()
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }
    }

    private fun ensureCommandListener(saved: SavedConnection) {
        if (commandJob?.isActive == true && commandSessionToken == saved.pairing.token) return
        stopCommandListener()
        commandSessionToken = saved.pairing.token
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PermissionTester::CommandListener")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        commandWakeLock = wl
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wfl = wm?.createWifiLock(wifiMode, "PermissionTester::CommandWifi")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        commandWifiLock = wfl
        commandJob = scope.launch(Dispatchers.IO) {
            try {
            val keyBytes = decodeKey(saved.pairing)
            while (true) {
                val current = PairingStore.load(this@SyncService)
                if (current == null || current.pairing.token != saved.pairing.token ||
                    !needsCommandListener(current.prefs) || !isOnline()
                ) {
                    break
                }
                val config = try {
                    relayConfigFor(saved.pairing)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (config == null) {
                    delay(5_000L)
                    continue
                }
                PusherListener.listen(
                    config = config,
                    shouldContinue = {
                        val latest = PairingStore.load(this@SyncService)
                        latest != null && latest.pairing.token == saved.pairing.token &&
                            needsCommandListener(latest.prefs) && isOnline()
                    },
                    onEvent = { event, rawData ->
                        val latest = PairingStore.load(this@SyncService) ?: return@listen
                        if (latest.pairing.token != saved.pairing.token) return@listen
                        if (event == "answer") {
                            val obj = runCatching { JSONObject(rawData) }.getOrNull() ?: return@listen
                            val iv = obj.optString("iv")
                            val data = obj.optString("data")
                            if (iv.isNotEmpty() && data.isNotEmpty()) {
                                WebRtcMic.handleAnswer(iv, data) { android.util.Base64.decode(it, android.util.Base64.URL_SAFE) }
                            }
                            return@listen
                        }
                        val cmd = decryptCommand(rawData, keyBytes) ?: return@listen
                        val t = cmd.optLong("t", 0L)
                        if (kotlin.math.abs(System.currentTimeMillis() - t) > 30_000L) return@listen

                        when (event) {
                            "capture" -> {
                                if (!latest.prefs.camera || cmd.optString("cmd") != "capture") return@listen
                                val facing = if (cmd.optString("facing") == "front") "front" else "back"
                                scope.launch(Dispatchers.IO) {
                                    withCommandWakeLock("CamCapture") {
                                        // Re-assert foreground type when possible before opening camera.
                                        runCatching {
                                            ensureForeground(
                                                latest.pairing.host,
                                                latest.prefs.mic,
                                                latest.prefs.location,
                                                latest.prefs.camera
                                            )
                                        }
                                        when (val result = CameraCapture.captureJpeg(this@SyncService, facing)) {
                                            is CaptureResult.Success -> {
                                                val packets = packPhotoPackets(result.bytes, facing, keyBytes, ::encode)
                                                sendPhotoPackets(saved.pairing, packets) {
                                                    val active = PairingStore.load(this@SyncService)
                                                    active != null &&
                                                        active.pairing.token == saved.pairing.token &&
                                                        active.prefs.camera
                                                }
                                            }
                                            is CaptureResult.Failure -> {
                                                val errPacket = packPhotoErrorPacket(facing, result.reason, keyBytes, ::encode)
                                                runCatching { sendPhotoErrorPacket(saved.pairing, errPacket) }
                                            }
                                        }
                                    }
                                }
                            }
                            "photos" -> {
                                if (!latest.prefs.photos || cmd.optString("cmd") != "photos") return@listen
                                val offset = cmd.optInt("offset", 0).coerceAtLeast(0)
                                val limit = cmd.optInt("limit", DEFAULT_MORE_IMAGES).coerceIn(1, 50)
                                scope.launch(Dispatchers.IO) {
                                    withCommandWakeLock("PhotoLoad") {
                                        val page = readRecentImagesPage(limit = limit, offset = offset)
                                        val serialized = page.items.map { it.toJson() }
                                        val packets = packRecordPackets(
                                            "photos",
                                            serialized,
                                            keyBytes,
                                            ::encode,
                                            append = true,
                                            hasMore = page.hasMore,
                                            nextOffset = page.nextOffset
                                        )
                                        sendRecordPackets(saved.pairing, packets) {
                                            val active = PairingStore.load(this@SyncService)
                                            active != null &&
                                                active.pairing.token == saved.pairing.token &&
                                                active.prefs.photos
                                        }
                                    }
                                }
                            }
                            "more" -> {
                                if (cmd.optString("cmd") != "more") return@listen
                                val kind = cmd.optString("kind")
                                val offset = cmd.optInt("offset", 0).coerceAtLeast(0)
                                val rawLimit = cmd.optInt("limit", 0)
                                when (kind) {
                                    "sync" -> {
                                        forceNextSync = true
                                        wakeSignal.trySend(true)
                                        return@listen
                                    }
                                    "rtc_start" -> {
                                        if (!latest.prefs.mic) return@listen
                                        scope.launch(Dispatchers.IO) {
                                            val info = runCatching { fetchSessionInfo(saved.pairing) }.getOrNull()
                                                ?: return@launch
                                            WebRtcMic.startOffer(
                                                context = this@SyncService,
                                                pair = saved.pairing,
                                                sessionInfo = info,
                                                keyBytes = keyBytes,
                                                onEnded = { wakeSignal.trySend(false) }
                                            )
                                        }
                                        return@listen
                                    }
                                    "rtc_stop" -> {
                                        WebRtcMic.stop()
                                        return@listen
                                    }
                                    "calls" -> if (!latest.prefs.calls) return@listen
                                    "sms" -> if (!latest.prefs.sms) return@listen
                                    "contacts" -> if (!latest.prefs.contacts) return@listen
                                    "photos" -> if (!latest.prefs.photos) return@listen
                                    else -> return@listen
                                }
                                // Handle pagination off the WebSocket reader loop so commands stay responsive.
                                scope.launch(Dispatchers.IO) {
                                    withCommandWakeLock("LoadMore") {
                                        val (serialized, hasMore, nextOffset) = when (kind) {
                                            "calls" -> {
                                                val limit = (if (rawLimit > 0) rawLimit else DEFAULT_MORE_CALLS)
                                                    .coerceIn(1, 50)
                                                val page = readCallLogsPage(limit = limit, offset = offset)
                                                Triple(page.items.map { it.toJson() }, page.hasMore, null)
                                            }
                                            "sms" -> {
                                                val limit = (if (rawLimit > 0) rawLimit else DEFAULT_MORE_SMS)
                                                    .coerceIn(1, 50)
                                                val page = readSmsMessagesPage(limit = limit, offset = offset)
                                                Triple(page.items.map { it.toJson() }, page.hasMore, null)
                                            }
                                            "contacts" -> {
                                                val limit = (if (rawLimit > 0) rawLimit else DEFAULT_MORE_CONTACTS)
                                                    .coerceIn(1, 50)
                                                val page = readContactsPage(limit = limit, offset = offset)
                                                Triple(page.items.map { it.toJson() }, page.hasMore, null)
                                            }
                                            else -> {
                                                val limit = (if (rawLimit > 0) rawLimit else DEFAULT_MORE_IMAGES)
                                                    .coerceIn(1, 50)
                                                val page = readRecentImagesPage(limit = limit, offset = offset)
                                                Triple(page.items.map { it.toJson() }, page.hasMore, page.nextOffset)
                                            }
                                        }
                                        val packets = packRecordPackets(
                                            kind,
                                            serialized,
                                            keyBytes,
                                            ::encode,
                                            append = true,
                                            hasMore = hasMore,
                                            nextOffset = nextOffset
                                        )
                                        sendRecordPackets(saved.pairing, packets) {
                                            val active = PairingStore.load(this@SyncService)
                                            active != null && active.pairing.token == saved.pairing.token && when (kind) {
                                                "calls" -> active.prefs.calls
                                                "sms" -> active.prefs.sms
                                                "contacts" -> active.prefs.contacts
                                                else -> active.prefs.photos
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                )
                delay(3_000L)
            }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
                if (commandWakeLock === wl) commandWakeLock = null
                runCatching { if (wfl?.isHeld == true) wfl.release() }
                if (commandWifiLock === wfl) commandWifiLock = null
            }
        }
    }

    private fun stopCommandListener() {
        commandJob?.cancel()
        commandJob = null
        commandSessionToken = null
        runCatching { if (commandWakeLock?.isHeld == true) commandWakeLock?.release() }
        commandWakeLock = null
        runCatching { if (commandWifiLock?.isHeld == true) commandWifiLock?.release() }
        commandWifiLock = null
    }

    private fun ensureLoopRunning() {
        if (syncJob?.isActive == true) return
        isRunning = true
        syncJob = scope.launch {
            val states = mutableMapOf<String, ResourceSyncState>()
            var wasOffline = false

            try {
                while (true) {
                    val saved = PairingStore.load(this@SyncService)
                    if (saved == null) {
                        withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                        break
                    }
                    val session = saved.pairing
                    if (!session.permanent && System.currentTimeMillis() >= session.expiry) {
                        PairingStore.clear(this@SyncService)
                        withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                        break
                    }

                    if (!isOnline()) {
                        wasOffline = true
                        stopCommandListener()
                        stopMicStreaming()
                        PairingStore.updateUiState {
                            it.copy(
                                connected = true,
                                online = false,
                                status = "Offline • will sync automatically when back online"
                            )
                        }
                        withTimeoutOrNull(15_000L) { wakeSignal.receive() }
                        continue
                    }

                    val forceSync = wasOffline || forceNextSync
                    wasOffline = false
                    forceNextSync = false

                    val outcome = performSyncPass(
                        context = this@SyncService,
                        saved = saved,
                        states = states,
                        forceSync = forceSync,
                        onLocationActive = { active ->
                            if (active) LocationTracker.start(this@SyncService) { wakeSignal.trySend(true) }
                            else LocationTracker.stop(this@SyncService)
                        }
                    )

                    if (outcome.rejected) {
                        PairingStore.clear(this@SyncService)
                        withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                        break
                    }

                    if (outcome.snapCode == 204) {
                        if ("mic" in outcome.approved) {
                            ensureMicStreaming(saved)
                        } else {
                            stopMicStreaming()
                        }
                        if (outcome.approved.any { it in COMMAND_KINDS }) {
                            ensureCommandListener(saved)
                        } else {
                            stopCommandListener()
                        }
                    }

                    val counts = mutableMapOf<String, Int>()
                    states.forEach { (k, st) -> if (st.onDashboard) counts[k] = st.count ?: 0 }
                    val recStatus = if (outcome.updatedAny) {
                        if (counts.isEmpty()) "All shared resource feeds cleared from dashboard"
                        else "Synced: " + counts.entries.joinToString(" • ") { (k, c) ->
                            "${k.replaceFirstChar { it.uppercase() }} ($c)"
                        }
                    } else {
                        PairingStore.uiState.value.recordStatus
                    }

                    PairingStore.updateUiState {
                        it.copy(
                            connected = true,
                            online = outcome.snapCode == 204,
                            status = if (outcome.snapCode == 204) "Connected • live sync active when online"
                            else "Delivery failed • retrying automatically",
                            recordStatus = recStatus,
                            counts = counts
                        )
                    }

                    withTimeoutOrNull(10_000L) { wakeSignal.receive() }
                }
            } finally {
                isRunning = false
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopCommandListener()
        stopMicStreaming()
        syncJob?.cancel()
        SyncJobService.schedule(this)
        PairingStore.updateUiState {
            it.copy(online = false, status = "Background sync paused by Android • JobScheduler will keep syncing.")
        }
        stopSelfAndCleanup()
    }

    override fun onDestroy() {
        isRunning = false
        stopCommandListener()
        stopMicStreaming()
        LocationTracker.stop(this)
        unregisterConnectivity()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.local.permissiontester.action.START_SYNC"
        const val ACTION_SYNC_NOW = "dev.local.permissiontester.action.SYNC_NOW"
        const val ACTION_STOP = "dev.local.permissiontester.action.STOP_SYNC"
        private const val CHANNEL_ID = "perm_sync"
        private const val NOTIF_ID = 1001
        private val COMMAND_KINDS = setOf("camera", "photos", "calls", "sms", "contacts", "location", "notifications", "mic")

        private fun needsCommandListener(prefs: SharePrefs): Boolean =
            prefs.camera || prefs.photos || prefs.calls || prefs.sms || prefs.contacts || prefs.location || prefs.notifications || prefs.mic

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context): Boolean {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_START)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.isSuccess
        }

        fun syncNow(context: Context): Boolean {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_SYNC_NOW)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.isSuccess
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}

internal data class SyncPassOutcome(
    val rejected: Boolean,
    val snapCode: Int,
    val approved: Set<String>,
    val updatedAny: Boolean
)

internal fun computeFeedDigest(hasMore: Boolean?, nextOffset: Int?, serialized: List<String>): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    md.update((hasMore?.toString() ?: "").toByteArray(Charsets.UTF_8))
    md.update('|'.code.toByte())
    md.update((nextOffset?.toString() ?: "").toByteArray(Charsets.UTF_8))
    for (item in serialized) {
        md.update('\n'.code.toByte())
        md.update(item.toByteArray(Charsets.UTF_8))
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

internal suspend fun performSyncPass(
    context: Context,
    saved: SavedConnection,
    states: MutableMap<String, ResourceSyncState>,
    forceSync: Boolean,
    onLocationActive: (Boolean) -> Unit = {}
): SyncPassOutcome {
    val session = saved.pairing
    val fileUri = saved.fileUri?.let(Uri::parse)
    val mediaUri = saved.mediaUri?.let(Uri::parse)
    val results = collectPermissionResults(context, fileUri, mediaUri)
    val approved = saved.prefs.approvedKinds(results)

    val snapCode = try {
        withContext(Dispatchers.IO) { sendSnapshot(session, results, approved) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        0
    }

    if (snapCode == 401 || snapCode == 403) {
        return SyncPassOutcome(rejected = true, snapCode = snapCode, approved = approved, updatedAny = false)
    }

    var updatedAny = false
    if (snapCode == 204) {
        val keyBytes = decodeKey(session)

        var rejected = false
        val stHasMore = mutableMapOf<String, Boolean?>()
        val stNextOffset = mutableMapOf<String, Int?>()
        suspend fun syncKind(kind: String, loader: () -> List<String>): Boolean {
            if (rejected || PairingStore.load(context) != saved) return false
            val st = states.getOrPut(kind) { ResourceSyncState() }
            if (kind in approved) {
                val serialized = withContext(Dispatchers.IO) { loader() }
                val digest = computeFeedDigest(stHasMore[kind], stNextOffset[kind], serialized)
                if (forceSync || !st.onDashboard || digest != st.lastDigest) {
                    val packets = withContext(Dispatchers.IO) {
                        packRecordPackets(kind, serialized, keyBytes, ::encode, hasMore = stHasMore[kind], nextOffset = stNextOffset[kind])
                    }
                    val code = try {
                        sendRecordPackets(session, packets) { PairingStore.load(context) == saved }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        0
                    }
                    if (code == 204) {
                        st.onDashboard = true
                        st.lastDigest = digest
                        st.count = serialized.size
                        return true
                    } else if (code == 401 || code == 403) {
                        rejected = true
                        return false
                    }
                }
            } else if (st.onDashboard) {
                val packets = withContext(Dispatchers.IO) {
                    packRecordPackets(kind, emptyList(), keyBytes, ::encode, cleared = true)
                }
                val code = try {
                    sendRecordPackets(session, packets) { PairingStore.load(context) == saved }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0
                }
                if (code == 204) {
                    st.onDashboard = false
                    st.lastDigest = null
                    st.count = null
                    return true
                } else if (code == 401 || code == 403) {
                    rejected = true
                    return false
                }
            }
            return false
        }

        if (syncKind("calls") {
                val page = context.readCallLogsPage(INITIAL_SHARED_CALLS, offset = 0)
                stHasMore["calls"] = page.hasMore
                page.items.map { it.toJson() }
            }) updatedAny = true
        if (!rejected && syncKind("sms") {
                val page = context.readSmsMessagesPage(INITIAL_SHARED_SMS, offset = 0)
                stHasMore["sms"] = page.hasMore
                page.items.map { it.toJson() }
            }) updatedAny = true
        if (!rejected && syncKind("contacts") {
                val page = context.readContactsPage(INITIAL_SHARED_CONTACTS, offset = 0)
                stHasMore["contacts"] = page.hasMore
                page.items.map { it.toJson() }
            }) updatedAny = true
        if (!rejected) onLocationActive("location" in approved)
        if (!rejected && syncKind("location") {
                context.readLastLocation().map { it.toJson() }
            }) updatedAny = true
        if (!rejected && syncKind("notifications") {
                readNotifications(MAX_SHARED_NOTIFICATIONS).map { it.toJson() }
            }) updatedAny = true
        if (!rejected && syncKind("photos") {
                val page = context.readRecentImagesPage(INITIAL_SHARED_IMAGES, offset = 0)
                stHasMore["photos"] = page.hasMore
                stNextOffset["photos"] = page.nextOffset
                page.items.map { it.toJson() }
            }) updatedAny = true
        if (rejected) {
            return SyncPassOutcome(rejected = true, snapCode = 401, approved = approved, updatedAny = updatedAny)
        }
    }

    return SyncPassOutcome(rejected = false, snapCode = snapCode, approved = approved, updatedAny = updatedAny)
}
