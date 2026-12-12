package dev.mandel.layer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import dev.mandel.layer.core.mobile.Node
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

private const val TAG = "LayerBt"

/**
 * Phone-to-phone sync over Bluetooth RFCOMM, reusing the HTTP sync protocol:
 * the listening phone pipes the Bluetooth stream into its loopback sync
 * server; the connecting phone's Go client talks to a loopback socket that is
 * piped out over Bluetooth. One exchange is two-way, so whichever phone
 * connects, both end up with each other's segments.
 *
 * Both phones run [run] at the same time (nightly alarm, or the button on
 * each). They alternate between listening and connecting for random lengths
 * of time so they don't stay in the same role.
 */
object BtSync {
    val SERVICE: UUID = UUID.fromString("4c617965-722d-7379-6e63-000000000001")

    @SuppressLint("MissingPermission")
    fun run(ctx: Context, durationMs: Long): String {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return "no Bluetooth"
        if (!adapter.isEnabled) return "Bluetooth is off"
        val phones = adapter.bondedDevices.filter {
            it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE
        }
        if (phones.isEmpty()) return "no paired phone (pair the phones in Bluetooth settings)"
        val node = Layer.node()
        node.flush()
        val port = node.serveLoopback().toInt()
        val deadline = System.currentTimeMillis() + durationMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (listenOnce(adapter, port, 3000 + Random.nextInt(6000))) {
                    node.refresh()
                    Layer.notifyChanged()
                    return "other phone synced with us"
                }
                for (d in phones) {
                    if (System.currentTimeMillis() >= deadline) break
                    connect(adapter, d, node)?.let { return it }
                }
            }
            return "other phone not found (is it running sync too?)"
        } finally {
            node.stopServe()
        }
    }

    /** Wait up to [timeoutMs] for the other phone; serve it to completion. */
    @SuppressLint("MissingPermission")
    private fun listenOnce(adapter: BluetoothAdapter, port: Int, timeoutMs: Int): Boolean {
        val server = adapter.listenUsingRfcommWithServiceRecord("layer sync", SERVICE)
        val bt = try {
            server.accept(timeoutMs)
        } catch (e: Exception) {
            return false // timeout
        } finally {
            server.close()
        }
        Log.i(TAG, "accepted ${bt.remoteDevice.address}")
        bridge(bt, Socket(LOOPBACK, port))
        return true
    }

    /** Connect to [d]; if it's listening, sync through it. Null if it isn't. */
    @SuppressLint("MissingPermission")
    private fun connect(adapter: BluetoothAdapter, d: BluetoothDevice, node: Node): String? {
        val bt: BluetoothSocket = d.createRfcommSocketToServiceRecord(SERVICE)
        try {
            bt.connect()
        } catch (e: Exception) {
            runCatching { bt.close() }
            return null
        }
        Log.i(TAG, "connected to ${d.address}")
        ServerSocket(0, 1, LOOPBACK).use { local ->
            val pipe = thread(name = "bt-bridge") {
                runCatching { local.accept().let { bridge(bt, it) } }
                runCatching { bt.close() }
            }
            return try {
                ("synced with ${d.name}: " + node.syncPeers("http://127.0.0.1:${local.localPort}")).also { Layer.notifyChanged() }
            } catch (e: Exception) {
                "error with ${d.name}: ${e.message}"
            } finally {
                local.close()
                runCatching { bt.close() }
                pipe.join(2000)
            }
        }
    }

    /** Copy both ways until either side closes, then close both. Blocks. */
    private fun bridge(bt: BluetoothSocket, tcp: Socket) {
        val closeAll = { runCatching { bt.close() }; runCatching { tcp.close() }; Unit }
        val up = thread(name = "bt->tcp") { pump(bt.inputStream, tcp.getOutputStream(), closeAll) }
        pump(tcp.getInputStream(), bt.outputStream, closeAll)
        up.join()
    }

    private fun pump(src: InputStream, dst: OutputStream, done: () -> Unit) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Exception) {
        } finally {
            done()
        }
    }
}

/**
 * IPv4 loopback, matching the Go server (ServeLoopback listens on 127.0.0.1)
 * and the http://127.0.0.1 URL the client dials. getLoopbackAddress() can be
 * ::1 on Android, which nothing listens on.
 */
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
