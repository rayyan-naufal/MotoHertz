package com.motohertz.intercom.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.PacketProtocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline Bluetooth Classic RFCOMM transport with 2-byte length-prefixed framing.
 *
 * Uses paired devices so no pairing prompts interrupt pocket operation.
 */
class BluetoothRfcommTransport(
    context: Context,
    private val peerAddressProvider: () -> String
) : Transport {

    private val appContext: Context = context.applicationContext
    private val bluetoothAdapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    override val id: TransportId = TransportId.BLUETOOTH_RFCOMM

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    private val running = AtomicBoolean(false)
    private var listener: TransportListener? = null
    private var workerThread: Thread? = null

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var outputStream: DataOutputStream? = null

    private val writeLock = Any()

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        if (running.get()) stop()

        this.listener = listener
        val adapter = bluetoothAdapter
        if (adapter == null) {
            updateState(TransportState.ERROR, "Bluetooth unsupported on this device")
            return
        }
        if (!hasBluetoothConnectPermission()) {
            updateState(TransportState.ERROR, "Bluetooth Connect permission required")
            return
        }
        if (!adapter.isEnabled) {
            updateState(TransportState.ERROR, "Bluetooth is disabled")
            return
        }

        running.set(true)
        updateState(TransportState.STARTING, "Starting Bluetooth RFCOMM")

        workerThread = Thread({
            if (role == TransportRole.HOST) {
                runHostLoop(adapter)
            } else {
                runClientLoop(adapter)
            }
        }, "MotoHertz-BtRfcomm").apply { start() }
    }

    override fun send(packet: PacketProtocol.Packet): Boolean {
        if (!running.get()) return false
        val out = outputStream ?: return false
        return synchronized(writeLock) {
            runCatching {
                val bytes = PacketProtocol.encode(packet)
                out.writeShort(bytes.size)
                out.write(bytes)
                out.flush()
                true
            }.onFailure {
                Log.w(TAG, "RFCOMM write failed: ${it.message}")
                closeActiveSocket()
            }.getOrDefault(false)
        }
    }

    override fun stop() {
        running.set(false)
        closeActiveSocket()
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerThread?.interrupt() }
        runCatching { workerThread?.join(500) }
        workerThread = null
        updateState(TransportState.STOPPED, "")
        listener = null
    }

    @SuppressLint("MissingPermission")
    private fun runHostLoop(adapter: BluetoothAdapter) {
        while (running.get()) {
            try {
                updateState(TransportState.SEARCHING, "Listening on Bluetooth RFCOMM")
                val server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, APP_UUID)
                serverSocket = server
                val socket = server.accept()
                runCatching { server.close() }
                serverSocket = null

                if (!running.get()) {
                    runCatching { socket.close() }
                    return
                }

                handleConnectedSocket(socket)
            } catch (t: Throwable) {
                if (!running.get()) return
                Log.w(TAG, "RFCOMM host accept error: ${t.message}")
                updateState(TransportState.SEARCHING, "Waiting for Bluetooth peer")
                sleepQuietly(RECONNECT_INITIAL_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runClientLoop(adapter: BluetoothAdapter) {
        var backoffMs = RECONNECT_INITIAL_MS
        while (running.get()) {
            val address = peerAddressProvider().trim()
            if (address.isEmpty() || !BluetoothAdapter.checkBluetoothAddress(address)) {
                updateState(TransportState.ERROR, "Select paired BT device in Settings")
                return
            }

            try {
                updateState(TransportState.CONNECTING, "Connecting BT $address")
                cancelDiscoveryIfPermitted(adapter)

                val device = adapter.getRemoteDevice(address)
                val socket = device.createRfcommSocketToServiceRecord(APP_UUID)
                activeSocket = socket
                socket.connect()

                backoffMs = RECONNECT_INITIAL_MS
                handleConnectedSocket(socket)
            } catch (t: Throwable) {
                closeActiveSocket()
                if (!running.get()) return
                Log.w(TAG, "RFCOMM client connect failed: ${t.message}")
                updateState(TransportState.SEARCHING, "Retrying BT in ${backoffMs / 1000}s")
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnectedSocket(socket: BluetoothSocket) {
        activeSocket = socket
        val out = DataOutputStream(BufferedOutputStream(socket.outputStream, 2048))
        val input = DataInputStream(BufferedInputStream(socket.inputStream, 2048))
        outputStream = out

        val peerName = runCatching { socket.remoteDevice?.name }.getOrNull().orEmpty()
            .ifBlank { socket.remoteDevice?.address ?: "Peer" }
        updateState(TransportState.CONNECTED, "BT $peerName")

        val frameBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        try {
            while (running.get() && socket.isConnected) {
                val frameLen = input.readUnsignedShort()
                if (frameLen < PacketProtocol.HEADER_SIZE || frameLen > PacketProtocol.MAX_PACKET_SIZE) {
                    Log.w(TAG, "Invalid RFCOMM frame length=$frameLen; closing link")
                    break
                }
                input.readFully(frameBuf, 0, frameLen)
                val packet = PacketProtocol.decode(frameBuf, frameLen) ?: continue
                listener?.onPacketReceived(id, packet)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.w(TAG, "RFCOMM read loop ended: ${t.message}")
            }
        } finally {
            closeActiveSocket()
            if (running.get()) {
                updateState(TransportState.SEARCHING, "Bluetooth link dropped")
            }
        }
    }

    private fun closeActiveSocket() {
        synchronized(writeLock) {
            outputStream = null
        }
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
    }

    @SuppressLint("MissingPermission")
    private fun cancelDiscoveryIfPermitted(adapter: BluetoothAdapter) {
        val canScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        if (canScan) {
            runCatching { adapter.cancelDiscovery() }
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun updateState(newState: TransportState, detail: String) {
        state = newState
        listener?.onTransportStateChanged(id, newState, detail)
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Interrupted during stop()
        }
    }

    companion object {
        private const val TAG = "BluetoothRfcomm"
        private const val SERVICE_NAME = "MotoHertzIntercom"
        val APP_UUID: UUID = UUID.fromString("8a2e5c10-4b7d-4e92-9f31-6d0b3a4c7e12")

        private const val RECONNECT_INITIAL_MS = 1_000L
        private const val RECONNECT_MAX_MS = 4_000L
    }
}
