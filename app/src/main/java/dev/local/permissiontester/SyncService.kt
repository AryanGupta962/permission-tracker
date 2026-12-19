package dev.local.permissiontester

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var syncJob: Job? = null
    private val wakeSignal = Channel<Boolean>(Channel.CONFLATED)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val saved = PairingStore.load(this)
                PairingStore.clear(this)
                syncJob?.cancel()
                if (saved != null) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { sendSnapshot(saved.pairing, emptyList(), stop = true) }
                        withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                    }
                } else {
                    stopSelfAndCleanup()
                }
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                val saved = PairingStore.load(this)
                if (saved == null) {
                    stopSelfAndCleanup()
                    return START_NOT_STICKY
                }
                ensureForeground(saved.pairing.host)
                ensureLoopRunning()
                wakeSignal.trySend(true)
                return START_STICKY
            }
            else -> {
                val saved = PairingStore.load(this)
                if (saved == null) {
                    stopSelfAndCleanup()
                    return START_NOT_STICKY
                }
                ensureForeground(saved.pairing.host)
                registerConnectivity()
                ensureLoopRunning()
                wakeSignal.trySend(true)
                return START_STICKY
            }
        }
    }

    private fun stopSelfAndCleanup() {
        unregisterConnectivity()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureForeground(host: String) {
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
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

    private fun ensureLoopRunning() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            val states = mutableMapOf<String, ResourceSyncState>()
            var lastFullRecordSync = 0L
            var wasOffline = false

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

                val now = System.currentTimeMillis()
                val forceSync = wasOffline || (now - lastFullRecordSync >= FULL_RESYNC_INTERVAL_MS)
                wasOffline = false

                val fileUri = saved.fileUri?.let(Uri::parse)
                val mediaUri = saved.mediaUri?.let(Uri::parse)
                val results = collectPermissionResults(this@SyncService, fileUri, mediaUri)

                val snapCode = try {
                    withContext(Dispatchers.IO) { sendSnapshot(session, results) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0
                }

                if (snapCode == 401 || snapCode == 403) {
                    PairingStore.clear(this@SyncService)
                    withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                    break
                }

                val snapStatus = if (snapCode == 204) {
                    "Connected • live sync active when online"
                } else {
                    "Delivery failed • retrying automatically"
                }

                var updatedAny = false
                if (snapCode == 204) {
                    val keyBytes = decodeKey(session)
                    val callGranted = !BuildConfig.BASIC && results.any { it.name == "Call history" && it.status == Status.GRANTED }
                    val smsGranted = !BuildConfig.BASIC && results.any { it.name == "SMS" && it.status == Status.GRANTED }
                    val contactsGranted = results.any { it.name == "Contacts" && it.status == Status.GRANTED }
                    val locationGranted = results.any { it.name == "Approximate location" && it.status == Status.GRANTED }
                    val notifGranted = results.any { it.name == "Notification access" && it.status == Status.GRANTED }
                    val fileGranted = results.any { it.name == "File" && it.status == Status.GRANTED } && fileUri != null
                    val mediaGranted = results.any { it.name == "Photo or video" && it.status == Status.GRANTED } && mediaUri != null
                    val filesGranted = fileGranted || mediaGranted

                    suspend fun syncKind(kind: String, enabled: Boolean, loader: () -> List<String>): Boolean {
                        val st = states.getOrPut(kind) { ResourceSyncState() }
                        if (enabled) {
                            val serialized = withContext(Dispatchers.IO) { loader() }
                            val digest = serialized.joinToString("\n")
                            if (forceSync || !st.onDashboard || digest != st.lastDigest) {
                                val packets = withContext(Dispatchers.IO) {
                                    packRecordPackets(kind, serialized, keyBytes, ::encode)
                                }
                                val code = try {
                                    sendRecordPackets(session, packets)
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
                                    throw CancellationException("Session rejected")
                                }
                            }
                        } else if (st.onDashboard) {
                            val packets = withContext(Dispatchers.IO) {
                                packRecordPackets(kind, emptyList(), keyBytes, ::encode, cleared = true)
                            }
                            val code = try {
                                sendRecordPackets(session, packets)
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
                            }
                        }
                        return false
                    }

                    try {
                        val p = saved.prefs
                        if (syncKind("calls", p.calls && callGranted) {
                                readCallLogs(MAX_SHARED_RECORDS).map { it.toJson() }
                            }) updatedAny = true
                        if (syncKind("sms", p.sms && smsGranted) {
                                readSmsMessages(MAX_SHARED_RECORDS).map { it.toJson() }
                            }) updatedAny = true
                        if (syncKind("contacts", p.contacts && contactsGranted) {
                                readContacts(MAX_SHARED_CONTACTS).map { it.toJson() }
                            }) updatedAny = true
                        if (syncKind("location", p.location && locationGranted) {
                                readLastLocation().map { it.toJson() }
                            }) updatedAny = true
                        if (syncKind("notifications", p.notifications && notifGranted) {
                                readNotifications(MAX_SHARED_NOTIFICATIONS).map { it.toJson() }
                            }) updatedAny = true
                        if (syncKind("files", p.files && filesGranted) {
                                readSelectedFiles(
                                    if (fileGranted) fileUri else null,
                                    if (mediaGranted) mediaUri else null
                                ).map { it.toJson() }
                            }) updatedAny = true
                        if (forceSync) lastFullRecordSync = System.currentTimeMillis()
                    } catch (e: CancellationException) {
                        if (e.message == "Session rejected") {
                            PairingStore.clear(this@SyncService)
                            withContext(Dispatchers.Main) { stopSelfAndCleanup() }
                            break
                        }
                        throw e
                    }
                }

                val counts = mutableMapOf<String, Int>()
                states.forEach { (k, st) -> if (st.onDashboard) counts[k] = st.count ?: 0 }
                val recStatus = if (updatedAny) {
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
                        online = snapCode == 204,
                        status = snapStatus,
                        recordStatus = recStatus,
                        counts = counts
                    )
                }

                val triggered = withTimeoutOrNull(10_000L) { wakeSignal.receive() }
                if (triggered == true) {
                    lastFullRecordSync = 0L
                }
            }
        }
    }

    override fun onDestroy() {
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
        private const val FULL_RESYNC_INTERVAL_MS = 20_000L

        fun start(context: Context) {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun syncNow(context: Context) {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_SYNC_NOW)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
