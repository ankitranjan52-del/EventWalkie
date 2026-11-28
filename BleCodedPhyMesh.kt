package com.finemark.eventwalkie.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Connectionless BLE 5.x Coded PHY (Long Range) flooding mesh.
 * Automatically falls back to BLE 1M PHY on budget devices without Coded PHY hardware.
 * Used for low-power peer discovery, SOS alerts, and multi-hop relay packets.
 */
class BleCodedPhyMesh(
    context: Context,
    private val localDeviceId: Short,
    private val onPacketReceived: (senderId: Short, channel: Byte, type: Byte, payload: ByteArray) -> Unit,
    private val onPeerDiscovered: (peerId: Short) -> Unit
) {
    companion object {
        val SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("0000FE99-0000-1000-8000-00805F9B34FB"))
        const val TYPE_BEACON: Byte = 0x01
        const val TYPE_SOS: Byte = 0x02
        const val TYPE_TEXT_CMD: Byte = 0x03
        const val DEFAULT_TTL: Byte = 3
    }

    private val bluetoothAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val seenPackets = ConcurrentHashMap<Int, Long>()
    private var currentAdvSet: AdvertisingSet? = null
    private var packetSeq: Short = 0

    val supportsCodedPhy: Boolean
        get() = bluetoothAdapter?.isLeCodedPhySupported == true &&
            bluetoothAdapter.isLeExtendedAdvertisingSupported

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getServiceData(SERVICE_UUID) ?: return
            if (data.size < 6) return

            val senderId = ((data[0].toInt() shl 8) or (data[1].toInt() and 0xFF)).toShort()
            if (senderId == localDeviceId) return

            val seq = ((data[2].toInt() shl 8) or (data[3].toInt() and 0xFF)).toShort()
            val channel = data[4]
            val ttlAndType = data[5].toInt()
            val ttl = (ttlAndType shr 4) and 0x0F
            val type = (ttlAndType and 0x0F).toByte()

            val dedupKey = (senderId.toInt() shl 16) or (seq.toInt() and 0xFFFF)
            val now = System.currentTimeMillis()
            if (seenPackets.putIfAbsent(dedupKey, now) != null) return

            // Clean old entries occasionally
            if (seenPackets.size > 200) {
                seenPackets.entries.removeIf { now - it.value > 15_000L }
            }

            onPeerDiscovered(senderId)
            val payload = data.copyOfRange(6, data.size)
            onPacketReceived(senderId, channel, type, payload)

            // Multi-hop flooding relay if TTL > 1
            if (ttl > 1 && type != TYPE_BEACON) {
                val relayed = data.copyOf()
                relayed[5] = (((ttl - 1) shl 4) or (type.toInt() and 0x0F)).toByte()
                broadcastRawFrame(relayed, durationMs = 400)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startScanning() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceData(SERVICE_UUID, ByteArray(0), ByteArray(0))
            .build()

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER) // Hardware-offloaded low battery scan
            .setLegacy(!supportsCodedPhy)

        if (supportsCodedPhy) {
            settingsBuilder.setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }

        try {
            scanner.startScan(listOf(filter), settingsBuilder.build(), scanCallback)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    fun sendPacket(channel: Byte, type: Byte, payload: ByteArray, ttl: Byte = DEFAULT_TTL) {
        packetSeq++
        val header = byteArrayOf(
            (localDeviceId.toInt() shr 8).toByte(),
            (localDeviceId.toInt() and 0xFF).toByte(),
            (packetSeq.toInt() shr 8).toByte(),
            (packetSeq.toInt() and 0xFF).toByte(),
            channel,
            (((ttl.toInt() and 0x0F) shl 4) or (type.toInt() and 0x0F)).toByte()
        )
        broadcastRawFrame(header + payload)
    }

    @SuppressLint("MissingPermission")
    private fun broadcastRawFrame(frame: ByteArray, durationMs: Int = 800) {
        val advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: return
        stopAdvertising()

        val paramsBuilder = AdvertisingSetParameters.Builder()
            .setConnectable(false)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)

        if (supportsCodedPhy) {
            paramsBuilder
                .setLegacyMode(false)
                .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
                .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
        } else {
            paramsBuilder.setLegacyMode(true)
        }

        val data = AdvertiseData.Builder()
            .addServiceData(SERVICE_UUID, frame)
            .setIncludeDeviceName(false)
            .build()

        try {
            advertiser.startAdvertisingSet(
                paramsBuilder.build(),
                data,
                null,
                null,
                null,
                durationMs / 10, // duration in 10ms units
                0,
                object : AdvertisingSetCallback() {
                    override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                        currentAdvSet = set
                    }
                }
            )
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        try {
            currentAdvSet?.let {
                bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(object : AdvertisingSetCallback() {})
            }
            currentAdvSet = null
        } catch (_: Exception) {
        }
    }
}
