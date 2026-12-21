package com.starrim.wristlink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.io.Closeable
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object WristLink {
    private const val ALIAS = "hajimi.wrist.v1"
    private val label = MutableStateFlow("联动未开启")
    private val online = MutableStateFlow(false)
    val state = label.asStateFlow()
    val connected = online.asStateFlow()
    fun report(text: String, up: Boolean = false) {
        label.value = text
        online.value = up
    }
    fun prefs(context: Context) = context.getSharedPreferences(ALIAS, Context.MODE_PRIVATE)
    fun allowed(context: Context) = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    fun address(context: Context): String = prefs(context).getString("peer", null).orEmpty()
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun key() = requireNotNull(store().getKey(ALIAS, null) as? SecretKey)
    fun provision(bytes: ByteArray) {
        require(bytes.size == 32)
        val policy = KeyProtection.Builder(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        store().setEntry(ALIAS, KeyStore.SecretKeyEntry(SecretKeySpec(bytes, "AES")), policy)
        bytes.fill(0)
    }
    fun start(context: Context, service: Class<out Service>) {
        if (!allowed(context)) return report("需要附近设备权限")
        prefs(context).edit().putBoolean("enabled", true).apply()
        runCatching { context.startForegroundService(Intent(context, service)) }.onFailure {
            prefs(context).edit().putBoolean("enabled", false).apply()
            report("请在前台重新开启")
        }
    }
    fun stop(context: Context, service: Class<out Service>, forget: Boolean = false) {
        prefs(context).edit().putBoolean("enabled", false).apply()
        context.stopService(Intent(context, service))
        if (forget) {
            prefs(context).edit().clear().apply()
            runCatching { store().deleteEntry(ALIAS) }
        }
        report(if (forget) "已解除配对" else "联动已暂停")
    }
}

// User-started connectedDevice service. No scans, no discoverability, no Internet listener.
@SuppressLint("MissingPermission")
internal abstract class WristService : Service() {
    protected abstract val phone: Boolean
    protected abstract val icon: Int
    protected abstract suspend fun session(channel: WristChannel, read: () -> String)
    protected open fun disconnected() {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    @Volatile private var active: Closeable? = null
    private val channelId = "hajimi_wrist_connection"
    private val notificationId = 13761

    override fun onBind(intent: Intent?) = null

    private fun notification(text: String): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val open = launch?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        val pause = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction("pause"),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId).setSmallIcon(icon).setContentTitle("Hajimi 腕伴")
            .setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "暂停", pause).build()).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause" || !WristLink.enabled(this) || !WristLink.allowed(this)) {
            WristLink.stop(this, javaClass)
            return START_NOT_STICKY
        }
        if (worker?.isActive == true) return START_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channelId, "腕伴连接", NotificationManager.IMPORTANCE_LOW))
        startForeground(notificationId, notification("正在连接"))
        worker = scope.launch {
            launch {
                WristLink.state.collect {
                    runCatching { manager.notify(notificationId, notification(it)) }
                }
            }
            connectLoop()
        }
        return START_STICKY
    }

    private suspend fun connectLoop() {
        var retry = 2L
        while (currentCoroutineContext().isActive && WristLink.enabled(this)) {
            val peer = WristLink.address(this)
            val prefs = WristLink.prefs(this)
            if (peer.isEmpty() && (phone || prefs.getLong("expires", 0) <= System.currentTimeMillis())) {
                WristLink.report("配对码已失效")
                prefs.edit().putBoolean("enabled", false).apply()
                stopSelf()
                break
            }
            try {
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter == null || !adapter.isEnabled) {
                    WristLink.report("请开启蓝牙")
                    delay(5000)
                    continue
                }
                WristLink.report(if (phone) "正在连接手表" else "等待手机连接")
                val socket = if (phone) {
                    val device = adapter.getRemoteDevice(peer)
                    check(device.bondState == BluetoothDevice.BOND_BONDED)
                    device.createRfcommSocketToServiceRecord(WristProtocol.service)
                } else {
                    adapter.listenUsingRfcommWithServiceRecord("Hajimi Wrist", WristProtocol.service).use { server ->
                        active = server
                        currentCoroutineContext().ensureActive()
                        if (peer.isEmpty()) {
                            val left = prefs.getLong("expires", 0) - System.currentTimeMillis()
                            server.accept(left.coerceIn(1L, 300000L).toInt())
                        } else server.accept()
                    }
                }
                socket.use {
                    active = it
                    currentCoroutineContext().ensureActive()
                    communicate(it, peer)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (WristLink.connected.value) retry = 2
                WristLink.report(if (WristLink.allowed(this)) "连接断开，正在重试" else "需要附近设备权限")
            } finally {
                active = null
                disconnected()
            }
            delay(retry * 1000)
            retry = (retry * 2).coerceAtMost(30)
        }
    }

    private suspend fun communicate(socket: BluetoothSocket, peer: String) = coroutineScope {
        val deadline = AtomicLong(SystemClock.elapsedRealtime() + 25000)
        val guard = launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val left = deadline.get() - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    delay(left)
                }
            } finally {
                // A failed writer also cancels this guard, unblocking the peer read.
                runCatching { socket.close() }
            }
        }
        try {
            if (phone) socket.connect()
            val device = socket.remoteDevice
            check(device.bondState == BluetoothDevice.BOND_BONDED)
            check(peer.isEmpty() || device.address == peer)
            val link = WristChannel(WristLink.key(), socket.inputStream, socket.outputStream, phone)
            link.authenticate()
            ensureActive()
            if (peer.isEmpty()) {
                val prefs = WristLink.prefs(this@WristService)
                check(prefs.getLong("expires", 0) > System.currentTimeMillis())
                check(prefs.edit().putString("peer", device.address).remove("expires").commit())
            }
            deadline.set(SystemClock.elapsedRealtime() + 150000)
            WristLink.report(if (phone) "手表已连接" else "手机已连接", true)
            session(link) {
                link.read().also { deadline.set(SystemClock.elapsedRealtime() + 150000) }
            }
        } finally {
            guard.cancel()
            runCatching { socket.close() }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { active?.close() }
        if (WristLink.enabled(this)) {
            WristLink.prefs(this).edit().putBoolean("enabled", false).apply()
            WristLink.report("联动已暂停")
        }
        super.onDestroy()
    }
}
