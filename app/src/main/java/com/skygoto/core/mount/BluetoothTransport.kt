@file:Suppress("DEPRECATION")

package com.skygoto.core.mount

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal suspend fun <T : Any> bounded(ms: Long, block: suspend () -> T): T =
    withTimeoutOrNull(ms) { block() } ?: throw IOException("BLE timeout ($ms ms)")

// Caller requests permissions before scan/connect. Revocation can still race cleanup.
@SuppressLint("MissingPermission")
class BluetoothTransport(context: Context, private val log: (String) -> Unit) :
    BluetoothGattCallback(), MountLink, AutoCloseable {
    private val app = context.applicationContext
    private val ready = MutableStateFlow(false)
    override val connected = ready.asStateFlow()
    private val serial = Mutex()
    private val events = Channel<String>(16)
    private val buffer = ReplyBuffer()
    private var replies: Channel<String>? = null
    private var gatt: BluetoothGatt? = null
    private var closed = false
    private lateinit var rx: BluetoothGattCharacteristic

    companion object {
        fun scan(context: Context) = callbackFlow {
            val scanner = context.getSystemService(BluetoothManager::class.java)
                ?.adapter?.bluetoothLeScanner ?: error("Bluetooth unavailable or disabled")
            val callback = object : ScanCallback() {
                override fun onScanResult(type: Int, result: ScanResult) {
                    trySend(result.device to result.scanRecord?.deviceName)
                }

                override fun onScanFailed(errorCode: Int) {
                    close(IOException("Scan error $errorCode"))
                }
            }
            scanner.startScan(callback)
            awaitClose { runCatching { scanner.stopScan(callback) } }
        }
    }

    @Synchronized
    private fun open(device: BluetoothDevice): BluetoothGatt {
        check(!closed && gatt == null)
        return checkNotNull(device.connectGatt(app, false, this, BluetoothDevice.TRANSPORT_LE))
            .also { gatt = it }
    }

    private suspend fun expect(name: String) {
        check(events.receive() == name) { "Unexpected GATT event awaiting $name" }
        log("GATT $name")
    }

    suspend fun connect(device: BluetoothDevice) = serial.withLock {
        try {
            bounded(15000) {
                val client = open(device)
                expect("connected")
                check(client.discoverServices())
                expect("services")
                val service = checkNotNull(client.getService(MountProtocol.SERVICE)) { "NUS missing" }
                rx = checkNotNull(service.getCharacteristic(MountProtocol.RX)) { "RX missing" }
                val tx = checkNotNull(service.getCharacteristic(MountProtocol.TX)) { "TX missing" }
                check(rx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
                    "Write with response unsupported"
                }
                check(tx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                check(client.setCharacteristicNotification(tx, true))
                val descriptor = checkNotNull(tx.getDescriptor(MountProtocol.CCCD))
                val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) {
                    check(client.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS)
                } else {
                    descriptor.value = value
                    check(client.writeDescriptor(descriptor))
                }
                expect("notify")
                synchronized(this@BluetoothTransport) {
                    check(!closed)
                    ready.value = true
                }
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override suspend fun request(command: String): String = serial.withLock {
        val bytes = MountProtocol.encode(command)
        val response = Channel<String>(1)
        val client = synchronized(this) {
            check(ready.value) { "BLE disconnected" }
            replies = response
            checkNotNull(gatt)
        }
        val reply = try {
            bounded(8000) {
                log("TX $command")
                // Default ATT MTU 23 minus three header bytes. LF only on final fragment.
                for (offset in bytes.indices step 20) {
                    val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + 20))
                    val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    if (Build.VERSION.SDK_INT >= 33) {
                        check(client.writeCharacteristic(rx, chunk, type) == BluetoothStatusCodes.SUCCESS)
                    } else {
                        rx.writeType = type
                        rx.value = chunk
                        check(client.writeCharacteristic(rx))
                    }
                    expect("written")
                }
                response.receive()
            }
        } catch (e: Exception) {
            // A late callback/prompt must never satisfy the next request.
            close()
            throw e
        } finally {
            synchronized(this) { replies = null }
        }
        MountStatusParser.checked(reply)
    }

    private fun event(name: String, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || events.trySend(name).isFailure) {
            fail("GATT $name status=$status")
        }
    }

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        when {
            status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED ->
                fail("Disconnected status=$status")
            newState == BluetoothProfile.STATE_CONNECTED -> event("connected", status)
        }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = event("services", status)

    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
        if (d.uuid == MountProtocol.CCCD) event("notify", status)
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
        if (c.uuid == MountProtocol.RX) event("written", status)
    }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        if (Build.VERSION.SDK_INT < 33) receive(c, c.value)
    }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        receive(c, value)
    }

    @Synchronized
    private fun receive(c: BluetoothGattCharacteristic, value: ByteArray) {
        if (closed || c.uuid != MountProtocol.TX) return
        try {
            for (frame in buffer.feed(value)) {
                log("RX $frame")
                val reply = frame.lines().filterNot { it.startsWith("Capstone-Mount ready.") }
                    .joinToString("\n").trim()
                if (reply.isNotEmpty()) replies?.trySend(reply)
            }
        } catch (e: Exception) {
            fail(e.toString())
        }
    }

    override fun close() = fail("BLE closed")

    @Synchronized
    private fun fail(reason: String) {
        if (closed) return
        closed = true
        ready.value = false
        val cause = IOException(reason)
        events.close(cause)
        replies?.close(cause)
        val client = gatt
        gatt = null
        runCatching { client?.disconnect() }
        runCatching { client?.close() }
        log(reason)
    }
}
