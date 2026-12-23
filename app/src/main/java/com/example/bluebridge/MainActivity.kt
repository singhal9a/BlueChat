package com.example.bluebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.*
import org.json.JSONObject
import java.io.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var web: WebView
    private val adapter: BluetoothAdapter? by lazy { (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter }
    private val peers = ConcurrentHashMap<String, Peer>()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private var server: BluetoothServerSocket? = null
    private var receiverRegistered = false
    private val uuid: UUID = UUID.fromString("4d2b6f70-8c4e-4d0a-9a6b-7a2b8c5d1e10")
    private val found = ConcurrentHashMap<String, BluetoothDevice>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        requestBtPermissions()
    }

    private fun requestBtPermissions() {
        val wanted = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 44) else ensureBluetooth()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 44 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) ensureBluetooth()
        else emit("error", "Bluetooth permissions are required.")
    }

    private fun ensureBluetooth() {
        val a = adapter ?: run { emit("error", "Bluetooth is unavailable on this device."); return }
        if (!a.isEnabled) startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 45) else startServer()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 45 && resultCode == RESULT_OK) startServer()
    }

    private fun startServer() {
        thread {
            try {
                server?.close()
                server = adapter?.listenUsingRfcommWithServiceRecord("BlueBridge", uuid)
                emit("status", "Listening for Bluetooth peers")
                while (!isFinishing) {
                    val socket = server?.accept() ?: break
                    attach(socket)
                }
            } catch (e: Exception) { emit("error", "Listener stopped: ${e.message}") }
        }
    }

    private fun discover() {
        try {
            val a = adapter ?: return
            found.clear()
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
            if (!receiverRegistered) {
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) else registerReceiver(receiver, filter)
                receiverRegistered = true
            }
            a.cancelDiscovery(); a.startDiscovery()
            emit("status", "Scanning for nearby Bluetooth devices")
        } catch (e: Exception) { emit("error", e.message ?: "Discovery failed") }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                @Suppress("DEPRECATION")
                val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                d?.let {
                    found[it.address] = it
                    val name = try { it.name ?: "Nearby device" } catch (_: Exception) { "Nearby device" }
                    emit("device", JSONObject().put("name", name).put("address", it.address).toString())
                }
            }
        }
    }

    private fun connect(address: String) {
        val device = found[address] ?: try { adapter?.getRemoteDevice(address) } catch (_: Exception) { null }
        if (device == null) { emit("error", "Device not found"); return }
        thread {
            try {
                adapter?.cancelDiscovery()
                val socket = device.createRfcommSocketToServiceRecord(uuid)
                socket.connect(); attach(socket)
            } catch (e: Exception) { emit("error", "Connection failed: ${e.message}") }
        }
    }

    private fun attach(socket: BluetoothSocket) {
        val address = socket.remoteDevice.address
        val peer = Peer(socket, address)
        peers[address] = peer
        emit("peer", JSONObject().put("address", address).put("name", try { socket.remoteDevice.name ?: "Bluetooth peer" } catch (_: Exception) { "Bluetooth peer" }).put("connected", true).toString())
        thread {
            try {
                val input = BufferedReader(InputStreamReader(socket.inputStream))
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.length > 12_000_000) continue
                    receive(JSONObject(line), address)
                }
            } catch (_: Exception) { }
            finally {
                peers.remove(address); try { socket.close() } catch (_: Exception) {}
                emit("peer", JSONObject().put("address", address).put("connected", false).toString())
            }
        }
    }

    private fun receive(packet: JSONObject, fromAddress: String) {
        val id = packet.optString("id")
        if (id.isBlank()) return
        if (packet.optString("type") == "ack") {
            emit("delivery", packet.toString())
            val ackTtl = packet.optInt("ttl", 0)
            if (ackTtl > 0) { packet.put("ttl", ackTtl - 1); peers.values.filter { it.address != fromAddress }.forEach { it.send(packet) } }
            return
        }
        if (!seen.add(id)) return
        emit("message", packet.toString())
        val ack = JSONObject().put("id", java.util.UUID.randomUUID().toString()).put("type", "ack").put("messageId", id).put("from", "peer").put("status", "delivered").put("ttl", 6)
        peers[fromAddress]?.send(ack)
        val ttl = packet.optInt("ttl", 0)
        if (ttl > 0) {
            packet.put("ttl", ttl - 1)
            peers.values.filter { it.address != fromAddress }.forEach { it.send(packet) }
        }
    }

    private fun broadcast(packet: JSONObject) {
        val id = packet.optString("id")
        seen.add(id)
        peers.values.forEach { it.send(packet) }
    }

    private fun emit(event: String, value: String) {
        runOnUiThread {
            val safe = JSONObject.quote(value)
            if (::web.isInitialized) web.evaluateJavascript("window.onNativeEvent && window.onNativeEvent(${JSONObject.quote(event)}, $safe)", null)
        }
    }

    inner class Bridge {
        @JavascriptInterface fun start() { runOnUiThread { ensureBluetooth(); discover() } }
        @JavascriptInterface fun scan() { discover() }
        @JavascriptInterface fun connect(address: String) { this@MainActivity.connect(address) }
        @JavascriptInterface fun sendText(text: String, room: String) {
            val p = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "text").put("from", "me").put("room", room).put("body", text).put("ttl", 6).put("createdAt", System.currentTimeMillis())
            emit("outgoing", p.toString()); broadcast(p)
        }
        @JavascriptInterface fun sendFile(name: String, mime: String, base64: String, room: String) {
            if (base64.length > 10_000_000) { emit("error", "File too large. Keep files under about 7 MB in this prototype."); return }
            val p = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "file").put("from", "me").put("room", room).put("name", name).put("mime", mime).put("data", base64).put("ttl", 6).put("createdAt", System.currentTimeMillis())
            emit("outgoing", p.toString()); broadcast(p)
        }
        @JavascriptInterface fun status(): String = JSONObject().put("device", adapter?.name ?: "Android").put("connected", peers.size).toString()
    }

    inner class Peer(val socket: BluetoothSocket, val address: String) {
        @Synchronized fun send(json: JSONObject) { try { val out = socket.outputStream; out.write((json.toString() + "\n").toByteArray(Charsets.UTF_8)); out.flush() } catch (_: Exception) {} }
    }

    override fun onDestroy() {
        if (receiverRegistered) try { unregisterReceiver(receiver) } catch (_: Exception) {}
        peers.values.forEach { try { it.socket.close() } catch (_: Exception) {} }
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
