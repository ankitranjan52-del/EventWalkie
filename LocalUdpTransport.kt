package com.finemark.eventwalkie.transport

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Zero-lag (<30ms) local Wi-Fi UDP broadcast voice transport.
 * Works over a Local-Only Hotspot (one staff phone acting as hub) OR any offline Wi-Fi router.
 */
class LocalUdpTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: Short,
    private val onAudioReceived: (senderId: Short, channel: Byte, audioData: ByteArray) -> Unit,
    private val onSosReceived: (senderId: Short) -> Unit
) {
    companion object {
        const val UDP_PORT = 45454
        const val PACKET_AUDIO: Byte = 0x10
        const val PACKET_SOS: Byte = 0x20
    }

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var socket: DatagramSocket? = null
    private var listenJob: Job? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun start() {
        if (listenJob != null) return
        multicastLock = wifiManager.createMulticastLock("EventWalkie::UdpLock").apply {
            setReferenceCounted(true)
            acquire()
        }

        listenJob = scope.launch(Dispatchers.IO) {
            try {
                socket = DatagramSocket(UDP_PORT).apply {
                    broadcast = true
                    reuseAddress = true
                }
                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)

                while (isActive) {
                    socket?.receive(packet)
                    val len = packet.length
                    if (len >= 4) {
                        val senderId = ((buf[0].toInt() shl 8) or (buf[1].toInt() and 0xFF)).toShort()
                        if (senderId != localDeviceId) {
                            val channel = buf[2]
                            val type = buf[3]
                            if (type == PACKET_AUDIO && len > 4) {
                                onAudioReceived(senderId, channel, buf.copyOfRange(4, len))
                            } else if (type == PACKET_SOS) {
                                onSosReceived(senderId)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun sendAudio(channel: Byte, audioData: ByteArray) {
        scope.launch(Dispatchers.IO) {
            sendPacket(channel, PACKET_AUDIO, audioData)
        }
    }

    fun sendSos(channel: Byte) {
        scope.launch(Dispatchers.IO) {
            sendPacket(channel, PACKET_SOS, ByteArray(0))
        }
    }

    private fun sendPacket(channel: Byte, type: Byte, payload: ByteArray) {
        val sock = socket ?: return
        val frame = ByteArray(4 + payload.size)
        frame[0] = (localDeviceId.toInt() shr 8).toByte()
        frame[1] = (localDeviceId.toInt() and 0xFF).toByte()
        frame[2] = channel
        frame[3] = type
        System.arraycopy(payload, 0, frame, 4, payload.size)

        try {
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            sock.send(DatagramPacket(frame, frame.size, broadcastAddr, UDP_PORT))
        } catch (_: Exception) {
        }
    }

    /**
     * Turns this single Android phone into an offline, zero-internet Wi-Fi hub
     * so nearby staff phones can connect with zero external hardware.
     */
    @SuppressLint("MissingPermission")
    fun startLocalHub(onResult: (ssid: String?, passphrase: String?) -> Unit) {
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                    hotspotReservation = reservation
                    @Suppress("DEPRECATION")
                    val config = reservation?.wifiConfiguration
                    onResult(config?.SSID, config?.preSharedKey)
                }

                override fun onFailed(reason: Int) {
                    onResult(null, null)
                }
            }, null)
        } catch (_: Exception) {
            onResult(null, null)
        }
    }

    fun stopLocalHub() {
        hotspotReservation?.close()
        hotspotReservation = null
    }

    fun stop() {
        listenJob?.cancel()
        listenJob = null
        socket?.close()
        socket = null
        stopLocalHub()
        if (multicastLock?.isHeld == true) multicastLock?.release()
    }
}
