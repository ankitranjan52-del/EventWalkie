package com.finemark.eventwalkie.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.finemark.eventwalkie.audio.LowLatencyAudioEngine
import com.finemark.eventwalkie.transport.BleCodedPhyMesh
import com.finemark.eventwalkie.transport.LocalUdpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

data class WalkieState(
    val shiftActive: Boolean = false,
    val isTransmitting: Boolean = false,
    val isReceiving: Boolean = false,
    val activeChannel: Byte = 1,
    val peerCount: Int = 0,
    val codedPhySupported: Boolean = false,
    val localHubInfo: String? = null,
    val lastAlert: String? = null
)

class WalkieForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val localDeviceId: Short = Random.nextInt(1, 32000).toShort()
    private val discoveredPeers = mutableSetOf<Short>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioEngine: LowLatencyAudioEngine? = null
    private var udpTransport: LocalUdpTransport? = null
    private var bleMesh: BleCodedPhyMesh? = null

    companion object {
        const val CHANNEL_ID = "event_walkie_channel"
        const val NOTIFICATION_ID = 101
        const val ACTION_START_SHIFT = "ACTION_START_SHIFT"
        const val ACTION_STOP_SHIFT = "ACTION_STOP_SHIFT"
        const val ACTION_PTT_DOWN = "ACTION_PTT_DOWN"
        const val ACTION_PTT_UP = "ACTION_PTT_UP"
        const val ACTION_SET_CHANNEL = "ACTION_SET_CHANNEL"
        const val ACTION_SOS = "ACTION_SOS"
        const val ACTION_TOGGLE_HUB = "ACTION_TOGGLE_HUB"
        const val EXTRA_CHANNEL = "EXTRA_CHANNEL"

        private val _state = MutableStateFlow(WalkieState())
        val state: StateFlow<WalkieState> = _state
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EventWalkie::PttWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SHIFT -> startShift()
            ACTION_STOP_SHIFT -> stopShift()
            ACTION_PTT_DOWN -> onPttDown()
            ACTION_PTT_UP -> onPttUp()
            ACTION_SET_CHANNEL -> {
                val ch = intent.getByteExtra(EXTRA_CHANNEL, 1)
                _state.value = _state.value.copy(activeChannel = ch)
            }
            ACTION_SOS -> triggerSos()
            ACTION_TOGGLE_HUB -> toggleLocalHub()
        }
        return START_STICKY
    }

    private fun startShift() {
        val notification = buildNotification("Shift Active • Listening (Low-Power Mesh)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        audioEngine = LowLatencyAudioEngine(serviceScope) { encodedFrame ->
            udpTransport?.sendAudio(_state.value.activeChannel, encodedFrame)
        }.also { it.prepare() }

        udpTransport = LocalUdpTransport(
            context = this,
            scope = serviceScope,
            localDeviceId = localDeviceId,
            onAudioReceived = { senderId, channel, audioData ->
                if (channel == _state.value.activeChannel) {
                    registerPeer(senderId)
                    audioEngine?.playIncomingFrame(audioData)
                }
            },
            onSosReceived = { senderId ->
                registerPeer(senderId)
                _state.value = _state.value.copy(lastAlert = "SOS RECEIVED FROM STAFF #$senderId!")
                flashTorchSos()
            }
        ).also { it.start() }

        bleMesh = BleCodedPhyMesh(
            context = this,
            localDeviceId = localDeviceId,
            onPacketReceived = { senderId, _, type, _ ->
                if (type == BleCodedPhyMesh.TYPE_SOS) {
                    _state.value = _state.value.copy(lastAlert = "BLE MESH SOS FROM STAFF #$senderId!")
                    flashTorchSos()
                }
            },
            onPeerDiscovered = { peerId -> registerPeer(peerId) }
        ).also {
            it.startScanning()
            it.sendPacket(_state.value.activeChannel, BleCodedPhyMesh.TYPE_BEACON, ByteArray(0))
        }

        _state.value = _state.value.copy(
            shiftActive = true,
            codedPhySupported = bleMesh?.supportsCodedPhy == true,
            lastAlert = null
        )
    }

    private fun registerPeer(peerId: Short) {
        synchronized(discoveredPeers) {
            discoveredPeers.add(peerId)
            _state.value = _state.value.copy(peerCount = discoveredPeers.size)
        }
    }

    private fun onPttDown() {
        if (!_state.value.shiftActive) return
        wakeLock?.acquire(30_000L)
        audioEngine?.startTransmitting()
        _state.value = _state.value.copy(isTransmitting = true)
        updateNotification("TRANSMITTING • CH 0${_state.value.activeChannel}")
    }

    private fun onPttUp() {
        audioEngine?.stopTransmitting()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        _state.value = _state.value.copy(isTransmitting = false)
        updateNotification("Shift Active • Listening (Low-Power Mesh)")
    }

    private fun triggerSos() {
        val ch = _state.value.activeChannel
        udpTransport?.sendSos(ch)
        bleMesh?.sendPacket(ch, BleCodedPhyMesh.TYPE_SOS, ByteArray(0))
        _state.value = _state.value.copy(lastAlert = "SOS BROADCAST SENT!")
        flashTorchSos()
    }

    private fun toggleLocalHub() {
        if (_state.value.localHubInfo != null) {
            udpTransport?.stopLocalHub()
            _state.value = _state.value.copy(localHubInfo = null)
        } else {
            udpTransport?.startLocalHub { ssid, pass ->
                val info = if (ssid != null) "HUB: $ssid | PASS: $pass" else "Hub failed (enable Wi-Fi)"
                _state.value = _state.value.copy(localHubInfo = info)
            }
        }
    }

    private fun flashTorchSos() {
        serviceScope.launch {
            val camManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@launch
            val cameraId = camManager.cameraIdList.firstOrNull() ?: return@launch
            try {
                repeat(4) {
                    camManager.setTorchMode(cameraId, true)
                    delay(180)
                    camManager.setTorchMode(cameraId, false)
                    delay(180)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopShift() {
        onPttUp()
        bleMesh?.stopScanning()
        bleMesh?.stopAdvertising()
        udpTransport?.stop()
        audioEngine?.release()
        _state.value = WalkieState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(statusText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("EventWalkie Offline Mesh")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(statusText: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Walkie-Talkie Active Shift",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
