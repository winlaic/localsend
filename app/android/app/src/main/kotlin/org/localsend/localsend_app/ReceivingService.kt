package org.localsend.localsend_app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.util.Log

/** Same-process foreground owner for discovery and incoming requests. */
class ReceivingService : Service() {
    companion object {
        const val STATUS = "localsend_receiving"
        const val REQUESTS = "localsend_incoming_request"
        private const val COMPLETED = "localsend_received_files"
        private const val STOP = "receiving.stop"
        private const val ACCEPT = "receiving.accept"
        private const val DECLINE = "receiving.decline"
        private const val STATUS_ID = 101
        private const val REQUEST_ID = 102
        private const val RESULT_ID = 103
        var instance: ReceivingService? = null
            private set
        var starting = false
            private set

        fun enable(ctx: Context, temporary: Boolean) {
            check(ReceivingSettings.lan(ctx) && ReceivingSettings.notifications(ctx))
            ReceivingSettings.enable(ctx, temporary)
            starting = true
            try {
                val intent = Intent(ctx, ReceivingService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
            } catch (e: Exception) {
                starting = false
                ReceivingSettings.disable(ctx)
                throw e
            }
        }

        fun disable(ctx: Context) {
            starting = false
            ReceivingSettings.disable(ctx)
            instance?.finishWhenIdle() ?: ctx.stopService(Intent(ctx, ReceivingService::class.java))
        }
    }

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private var multicast: WifiManager.MulticastLock? = null
    private var wake: PowerManager.WakeLock? = null
    private var progress: String? = null
    private var pending: String? = null
    private var stopping = false
    private var foreground = false
    private var registered = false
    private val expired = Runnable { disable(this) }
    private val initTimeout = Runnable { if (!ReceiverRuntime.ready) failed() }
    private val networkChanged = Runnable {
        if (instance !== this || stopping) return@Runnable
        if (!ReceivingSettings.lan(this) || !ReceivingSettings.notifications(this)) {
            disable(this)
            return@Runnable
        }
        ReceiverRuntime.event("network")
    }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = changed()
        override fun onLost(network: Network) = changed()
        private fun changed() {
            main.removeCallbacks(networkChanged)
            main.postDelayed(networkChanged, 400)
        }
    }

    // Network events refresh discovery. Neither the callback nor Wi-Fi multicast
    // support is a prerequisite for listening on the wildcard sockets.
    private fun watchNetworks() {
        if (registered) return
        try {
            val request = NetworkRequest.Builder().apply {
                if (Build.VERSION.SDK_INT >= 30) {
                    clearCapabilities()
                } else {
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                }
            }.build()
            connectivity.registerNetworkCallback(request, callback)
            registered = true
        } catch (e: RuntimeException) {
            Log.w("LocalSend", "Network change notifications unavailable", e)
        }
    }

    private fun acquireMulticast() {
        if (multicast?.isHeld == true) return
        try {
            multicast = applicationContext.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("LocalSend:discovery")?.apply { setReferenceCounted(false); acquire() }
        } catch (e: RuntimeException) {
            Log.w("LocalSend", "Wi-Fi multicast lock unavailable", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        starting = false
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannels(listOf(
                NotificationChannel(STATUS, getString(R.string.receiving_tile), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(REQUESTS, getString(R.string.receiving_request), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(COMPLETED, getString(R.string.receiving_result), NotificationManager.IMPORTANCE_DEFAULT)
            ))
        }
        notifications.cancel(REQUEST_ID)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starting = false
        when (intent?.action) {
            STOP -> disable(this)
            ACCEPT, DECLINE -> {
                val id = intent.data?.lastPathSegment
                if (id != null && id == pending) {
                    // Before Android 12 an action posted while unlocked can outlive a screen lock.
                    if (intent.action == ACCEPT && legacyAcceptLocked()) return START_STICKY
                    ReceiverRuntime.event("decision", mapOf("id" to id, "accept" to (intent.action == ACCEPT)))
                } else if (pending == null && !foreground) stopSelf()
            }
            else -> {
                if (!ReceivingSettings.wanted(this) || !ReceivingSettings.lan(this) || !ReceivingSettings.notifications(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    stopping = false
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(STATUS_ID, status(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    } else startForeground(STATUS_ID, status())
                    foreground = true
                    main.removeCallbacks(expired)
                    val end = ReceivingSettings.deadline(this)
                    if (end != 0L) main.postDelayed(expired, (end - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    watchNetworks()
                    acquireMulticast()
                    ReceiverRuntime.start(this)
                    main.removeCallbacks(initTimeout)
                    main.postDelayed(initTimeout, 30_000)
                    refresh()
                } catch (e: Exception) {
                    Log.e("LocalSend", "Cannot start receiving", e)
                    failed()
                    return START_NOT_STICKY
                }
            }
        }
        return if (stopping) START_NOT_STICKY else START_STICKY
    }

    private fun finishWhenIdle() {
        stopping = true
        releaseMulticast()
        pending?.let { ReceiverRuntime.event("decision", mapOf("id" to it, "accept" to false)) }
        if (progress == null) stopSelf() else refresh()
    }

    fun failed() {
        notifications.notify(RESULT_ID, builder(COMPLETED).setContentTitle(getString(R.string.receiving_failed)).setAutoCancel(true).build())
        disable(this)
    }

    fun refresh() {
        if (foreground) notifications.notify(STATUS_ID, status())
        QuickTileService.refresh(this)
    }

    fun transfer(text: String?) {
        progress = text
        if (text == null) {
            if (wake?.isHeld == true) wake?.release()
            wake = null
            if (stopping) stopSelf()
        } else if (wake?.isHeld != true) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalSend:transfer").apply {
                    setReferenceCounted(false)
                    acquire(10 * 60_000L)
                }
        }
        refresh()
    }

    private fun status(): Notification {
        val end = ReceivingSettings.deadline(this)
        val text = progress ?: getString(if (ReceiverRuntime.ready) R.string.receiving_ready else R.string.receiving_starting)
        val builder = builder(STATUS).setContentTitle(getString(R.string.receiving_title))
            .setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
        if (!stopping) builder.addAction(android.R.drawable.ic_media_pause, getString(R.string.receiving_stop), action(STOP))
        if (end != 0L && !stopping) builder.setWhen(System.currentTimeMillis() + end - SystemClock.elapsedRealtime())
            .setUsesChronometer(true).setChronometerCountDown(true)
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    private fun legacyAcceptLocked() =
        Build.VERSION.SDK_INT < 31 && getSystemService(KeyguardManager::class.java).isDeviceLocked

    fun showRequest(id: String, sender: String, count: Int, message: Boolean): Boolean {
        if (stopping || !ReceivingSettings.wanted(this) || !ReceivingSettings.notifications(this)) return false
        // SystemUI may group previous results with a new request, hiding both actions.
        notifications.cancel(RESULT_ID)
        pending = id
        // Let SystemUI choose between details and an action-free preview using
        // the user's lock-screen privacy settings, including after unlocking.
        val preview = builder(REQUESTS)
            .setContentTitle(getString(R.string.receiving_new_request))
            .setContentText(getString(R.string.receiving_unlock))
            .build()
        val builder = builder(REQUESTS)
            .setContentTitle(getString(R.string.receiving_from, sender))
            .setContentText(when {
                message -> getString(R.string.receiving_message)
                count == 1 -> getString(R.string.receiving_one_file)
                else -> getString(R.string.receiving_files, count)
            })
            .setPriority(Notification.PRIORITY_HIGH)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(preview)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.receiving_decline), action(DECLINE, id))
        if (!message && !legacyAcceptLocked()) {
            val accept = Notification.Action.Builder(null, getString(R.string.receiving_accept), action(ACCEPT, id))
            if (Build.VERSION.SDK_INT >= 31) accept.setAuthenticationRequired(true)
            builder.addAction(accept.build())
        }
        notifications.notify(REQUEST_ID, builder.build())
        return true
    }

    fun dismiss(id: String) {
        if (id == pending) {
            pending = null
            notifications.cancel(REQUEST_ID)
        }
    }

    fun completed(success: Boolean) {
        notifications.notify(RESULT_ID, builder(COMPLETED)
            .setContentTitle(getString(if (success) R.string.receiving_done else R.string.receiving_error))
            .setAutoCancel(true).build())
    }

    // Unlike extras, the data URI participates in PendingIntent identity. A delayed
    // action from request A must never be retargeted to a new request B.
    private fun action(name: String, id: String = ""): PendingIntent {
        val intent = Intent(this, ReceivingService::class.java).setAction(name)
            .setData(Uri.Builder().scheme("localsend").authority("receive").appendPath(id).build())
        return PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun builder(channel: String): Notification.Builder {
        val open = MainActivity.createDefaultIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel) else Notification.Builder(this)
        return builder.setSmallIcon(R.mipmap.ic_launcher_quicktile_foreground)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
    }

    private fun releaseMulticast() {
        if (multicast?.isHeld == true) multicast?.release()
        multicast = null
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (registered) connectivity.unregisterNetworkCallback(callback)
        pending?.let { dismiss(it) }
        releaseMulticast()
        if (wake?.isHeld == true) wake?.release()
        instance = null
        ReceiverRuntime.stopped()
        QuickTileService.refresh(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
