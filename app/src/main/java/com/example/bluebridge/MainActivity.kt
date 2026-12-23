package com.example.bluebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.net.Uri
import android.provider.MediaStore
import android.content.ContentValues
import android.util.Base64
import android.webkit.*
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }
    private val peers = ConcurrentHashMap<String, Peer>()
    private val peerNames = ConcurrentHashMap<String, String>()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val found = ConcurrentHashMap<String, BluetoothDevice>()
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    private data class IncomingTransfer(val file: File, val name: String, val mime: String, val totalBytes: Long, var receivedBytes: Long = 0)
    private val incomingTransfers = ConcurrentHashMap<String, IncomingTransfer>()
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var serverStarting = false
    @Volatile private var receiverRegistered = false
    @Volatile private var discoverabilityRequested = false
    @Volatile private var localDisplayName = "Huddle user"
    private val uuid: UUID = UUID.fromString("4d2b6f70-8c4e-4d0a-9a6b-7a2b8c5d1e10")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.fileChooserCallback?.onReceiveValue(null)
                if (filePathCallback == null) return false
                this@MainActivity.fileChooserCallback = filePathCallback
                return try {
                    val chooserIntent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    startActivityForResult(chooserIntent, 47)
                    true
                } catch (e: Exception) {
                    this@MainActivity.fileChooserCallback = null
                    filePathCallback.onReceiveValue(null)
                    emit("error", "Could not open the file picker: ${e.message ?: e.javaClass.simpleName}")
                    false
                }
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        requestBtPermissions()
    }

    private fun hasBtPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun requestBtPermissions() {
        if (hasBtPermissions()) {
            ensureBluetooth()
            discover()
            return
        }
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        emit("status", "Waiting for Bluetooth permissions…")
        requestPermissions(required, 44)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 44 && hasBtPermissions()) {
            ensureBluetooth()
            discover()
        } else if (requestCode == 44) {
            emit("error", "Bluetooth permissions were denied. Allow Nearby devices permission in Android Settings and reopen Huddle.")
        }
    }

    private fun ensureBluetooth() {
        try {
            val bluetooth = adapter
            if (bluetooth == null) {
                emit("error", "Bluetooth is unavailable on this device.")
                return
            }
            if (!bluetooth.isEnabled) {
                emit("status", "Please enable Bluetooth to continue.")
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 45)
            } else {
                startServer()
                requestDiscoverability()
            }
        } catch (e: Exception) {
            emit("error", "Bluetooth initialisation failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Deprecated("Deprecated in Android API; retained for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 46) {
            discoverabilityRequested = false
            if (resultCode > 0) {
                discoverabilityRequested = true
                emit("status", "This phone is discoverable for up to 5 minutes. Keep Huddle open.")
            } else {
                emit("error", "Discoverability was not allowed. The other phone may not be able to find this phone.")
            }
        } else if (requestCode == 45) {
            if (resultCode == RESULT_OK) {
                startServer()
                requestDiscoverability()
                discover()
            } else {
                emit("error", "Bluetooth was not enabled. Enable it and tap Scan.")
            }
        } else if (requestCode == 47) {
            val callback = fileChooserCallback
            fileChooserCallback = null
            callback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        }
    }

    private fun requestDiscoverability() {
        if (Build.VERSION.SDK_INT < 31 || !hasBtPermissions()) return
        if (discoverabilityRequested) return
        try {
            discoverabilityRequested = true
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
            }
            emit("status", "Please allow Huddle to make this phone discoverable for up to 5 minutes.")
            startActivityForResult(intent, 46)
        } catch (e: Exception) {
            discoverabilityRequested = false
            emit("error", "Could not request Bluetooth discoverability: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun startServer() {
        synchronized(this) {
            if (serverStarting || server != null) return
            serverStarting = true
        }
        thread(name = "Huddle-RFCOMM-listener") {
            try {
                val listeningSocket = adapter?.listenUsingRfcommWithServiceRecord("Huddle", uuid)
                    ?: throw IllegalStateException("Bluetooth adapter unavailable")
                server = listeningSocket
                emit("status", "Huddle listener ready; waiting for an incoming connection")
                while (!isFinishing) {
                    val socket = listeningSocket.accept()
                    emit("status", "Incoming Bluetooth socket accepted; completing handshake…")
                    attach(socket)
                }
            } catch (e: Exception) {
                if (!isFinishing) emit("error", "Bluetooth listener error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                try { server?.close() } catch (_: Exception) {}
                server = null
                serverStarting = false
            }
        }
    }

    private fun discover() {
        if (!hasBtPermissions()) {
            emit("status", "Waiting for Bluetooth permissions before scanning.")
            return
        }
        try {
            val bluetooth = adapter ?: run {
                emit("error", "Bluetooth is unavailable on this device.")
                return
            }
            found.clear()
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
            if (!receiverRegistered) {
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(receiver, filter)
                }
                receiverRegistered = true
            }
            bluetooth.cancelDiscovery()
            val started = bluetooth.startDiscovery()
            emit("status", if (started) "Scanning for nearby Bluetooth devices…" else "Bluetooth scan could not start. Check Bluetooth and try again.")
        } catch (e: Exception) {
            emit("error", "Bluetooth scan failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_FOUND) return
            try {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                device?.let {
                    found[it.address] = it
                    val friendlyName = try { it.name?.takeIf { n -> n.isNotBlank() } ?: "Nearby device" }
                    catch (_: SecurityException) { "Nearby device" }
                    emit(
                        "device",
                        JSONObject().put("name", friendlyName).put("address", it.address).toString()
                    )
                }
            } catch (e: Exception) {
                emit("error", "Could not read a nearby Bluetooth device: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun connect(address: String) {
        if (!hasBtPermissions()) {
            emit("error", "Bluetooth permission is missing. Allow Nearby devices permission and try again.")
            return
        }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            emit("error", "The selected Bluetooth address is invalid. Scan again.")
            return
        }
        if (peers.containsKey(address) || !connecting.add(address)) return

        val device = try {
            found[address] ?: adapter?.getRemoteDevice(address)
        } catch (e: Exception) {
            connecting.remove(address)
            emit("connectionFailed", JSONObject().put("address", address).put("reason", e.message ?: "Device lookup failed").toString())
            return
        }

        if (device == null) {
            connecting.remove(address)
            emit("connectionFailed", JSONObject().put("address", address).put("reason", "Device not found. Scan again.").toString())
            return
        }

        val deviceName = try { device.name ?: "nearby device" } catch (_: Exception) { "nearby device" }
        emit("connecting", JSONObject().put("address", address).put("name", deviceName).toString())

        thread(name = "Huddle-RFCOMM-connect") {
            var socket: BluetoothSocket? = null
            try {
                emit("status", "Stopping Bluetooth discovery before connecting…")
                adapter?.cancelDiscovery()
                emit("status", "Creating secure Huddle Bluetooth socket…")
                socket = device.createRfcommSocketToServiceRecord(uuid)
                emit("status", "Negotiating secure Bluetooth connection with $deviceName…")
                socket.connect()
                emit("status", "Bluetooth connection established; exchanging app identity…")
                attach(socket)
                socket = null
            } catch (e: Exception) {
                try { socket?.close() } catch (_: Exception) {}
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                emit("connectionFailed", JSONObject().put("address", address).put("reason", reason).toString())
            } finally {
                connecting.remove(address)
            }
        }
    }

    private fun attach(socket: BluetoothSocket) {
        val address = socket.remoteDevice.address
        val peer = Peer(socket, address)
        peers[address] = peer

        val systemName = try { socket.remoteDevice.name?.takeIf { it.isNotBlank() } }
        catch (_: Exception) { null }
        val display = peerNames[address] ?: systemName ?: "Bluetooth peer"
        emit(
            "peer",
            JSONObject().put("address", address).put("name", display).put("connected", true).toString()
        )

        peer.send(
            JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("type", "hello")
                .put("displayName", localDisplayName)
        )

        thread(name = "Huddle-peer-reader") {
            try {
                val input = BufferedReader(InputStreamReader(socket.inputStream))
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.length > 12_000_000) continue
                    receive(JSONObject(line), address)
                }
            } catch (_: Exception) {
            } finally {
                peers.remove(address)
                peerNames.remove(address)
                try { socket.close() } catch (_: Exception) {}
                emit("peer", JSONObject().put("address", address).put("connected", false).toString())
            }
        }
    }

    private fun receive(packet: JSONObject, fromAddress: String) {
        val type = packet.optString("type")
        if (type == "hello") {
            val name = packet.optString("displayName").trim().take(32).ifBlank { "Bluetooth peer" }
            peerNames[fromAddress] = name
            emit("peer", JSONObject().put("address", fromAddress).put("name", name).put("connected", true).toString())
            return
        }

        val id = packet.optString("id")
        if (id.isBlank()) return
        if (type == "fileStart" || type == "fileChunk" || type == "fileEnd") {
            if (!seen.add(id)) return
            try {
                when (type) {
                    "fileStart" -> {
                        val transferId = packet.optString("transferId")
                        val name = packet.optString("name").ifBlank { "attachment" }
                        val mime = packet.optString("mime").ifBlank { "application/octet-stream" }
                        val total = packet.optLong("size", -1L)
                        if (transferId.isBlank() || total < 0L) throw IllegalArgumentException("Invalid file transfer details")
                        val temp = File.createTempFile("bluebridge_", ".part", cacheDir)
                        incomingTransfers[transferId] = IncomingTransfer(temp, name, mime, total)
                        emit("fileReceiveProgress", JSONObject().put("transferId", transferId).put("name", name).put("received", 0).put("total", total).toString())
                    }
                    "fileChunk" -> {
                        val transferId = packet.optString("transferId")
                        val transfer = incomingTransfers[transferId] ?: throw IllegalStateException("File transfer was not started")
                        val bytes = Base64.decode(packet.optString("data"), Base64.NO_WRAP)
                        FileOutputStream(transfer.file, true).use { it.write(bytes) }
                        transfer.receivedBytes += bytes.size
                        emit("fileReceiveProgress", JSONObject().put("transferId", transferId).put("name", transfer.name).put("received", transfer.receivedBytes).put("total", transfer.totalBytes).toString())
                    }
                    "fileEnd" -> {
                        val transferId = packet.optString("transferId")
                        val transfer = incomingTransfers.remove(transferId) ?: throw IllegalStateException("File transfer was not found")
                        if (transfer.receivedBytes != transfer.totalBytes) {
                            transfer.file.delete()
                            throw IllegalStateException("Attachment incomplete (${transfer.receivedBytes} of ${transfer.totalBytes} bytes received)")
                        }
                        val savedUri = saveIncomingFile(transfer)
                        transfer.file.delete()
                        emit("fileReceived", JSONObject().put("transferId", transferId).put("name", transfer.name).put("mime", transfer.mime).put("size", transfer.totalBytes).put("uri", savedUri?.toString() ?: "").put("location", "Downloads/Huddle").toString())
                    }
                }
                relayPacket(packet, fromAddress)
            } catch (e: Exception) {
                emit("fileTransferError", JSONObject().put("name", packet.optString("name", "Attachment")).put("reason", e.message ?: e.javaClass.simpleName).toString())
            }
            return
        }
        if (type == "ack") {
            emit("delivery", packet.toString())
            val ackTtl = packet.optInt("ttl", 0)
            if (ackTtl > 0) {
                packet.put("ttl", ackTtl - 1)
                peers.values.filter { it.address != fromAddress }.forEach { it.send(packet) }
            }
            return
        }
        if (!seen.add(id)) return

        emit("message", packet.toString())
        val ack = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("type", "ack")
            .put("messageId", id)
            .put("from", "peer")
            .put("status", "delivered")
            .put("ttl", 6)
        peers[fromAddress]?.send(ack)

        val ttl = packet.optInt("ttl", 0)
        if (ttl > 0) {
            packet.put("ttl", ttl - 1)
            peers.values.filter { it.address != fromAddress }.forEach { it.send(packet) }
        }
    }

    private fun relayPacket(packet: JSONObject, fromAddress: String) {
        val ttl = packet.optInt("ttl", 0)
        if (ttl > 0) {
            packet.put("ttl", ttl - 1)
            peers.values.filter { it.address != fromAddress }.forEach { it.send(packet) }
        }
    }

    private fun broadcast(packet: JSONObject): Int {
        val id = packet.optString("id")
        if (id.isNotBlank()) seen.add(id)
        return peers.values.count { it.send(packet) }
    }

    private fun saveIncomingFile(transfer: IncomingTransfer): Uri? {
        val safeName = transfer.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, transfer.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Huddle")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create a file in Downloads")
            try {
                contentResolver.openOutputStream(uri)?.use { output -> FileInputStream(transfer.file).use { input -> input.copyTo(output) } }
                    ?: throw IllegalStateException("Could not write the received attachment")
                val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, ready, null, null)
                return uri
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
        }
        val directory = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Huddle").apply { mkdirs() }
        val destination = File(directory, safeName)
        FileInputStream(transfer.file).use { input -> FileOutputStream(destination).use { output -> input.copyTo(output) } }
        return Uri.fromFile(destination)
    }


    private fun emit(event: String, value: String) {
        runOnUiThread {
            if (::web.isInitialized) {
                web.evaluateJavascript(
                    "window.onNativeEvent && window.onNativeEvent(${JSONObject.quote(event)}, ${JSONObject.quote(value)})",
                    null
                )
            }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun start() {
            runOnUiThread {
                if (hasBtPermissions()) {
                    ensureBluetooth()
                    discover()
                } else {
                    emit("status", "Waiting for Bluetooth permissions…")
                }
            }
        }

        @JavascriptInterface fun scan() {
            runOnUiThread { discover() }
        }

        @JavascriptInterface fun connect(address: String) {
            this@MainActivity.connect(address)
        }

        @JavascriptInterface
        fun setDisplayName(name: String) {
            val cleaned = name.trim().replace(Regex("[\\r\\n]"), "").take(32)
            localDisplayName = cleaned.ifBlank { "Huddle user" }
            peers.values.forEach { peer ->
                peer.send(
                    JSONObject()
                        .put("id", UUID.randomUUID().toString())
                        .put("type", "hello")
                        .put("displayName", localDisplayName)
                )
            }
        }

        @JavascriptInterface
        fun sendText(text: String, room: String, messageId: String): Boolean {
            if (peers.isEmpty()) {
                emit("sendFailed", JSONObject().put("messageId", messageId).put("reason", "No Bluetooth peer is connected. Connect first, then send your message.").toString())
                return false
            }
            val packet = JSONObject()
                .put("id", messageId)
                .put("type", "text")
                .put("from", "me")
                .put("fromName", localDisplayName)
                .put("room", room)
                .put("body", text)
                .put("ttl", 6)
                .put("createdAt", System.currentTimeMillis())
            val sentCount = broadcast(packet)
            return if (sentCount > 0) {
                emit("sent", JSONObject().put("messageId", messageId).toString())
                true
            } else {
                emit("sendFailed", JSONObject().put("messageId", messageId).put("reason", "Bluetooth could not send the message.").toString())
                false
            }
        }

        @JavascriptInterface
        fun beginFileTransfer(transferId: String, name: String, mime: String, size: Long, room: String): Boolean {
            if (peers.isEmpty()) {
                emit("fileTransferError", JSONObject().put("name", name).put("reason", "Connect to a nearby person before sharing a file.").toString())
                return false
            }
            val packet = JSONObject().put("id", "$transferId:start").put("type", "fileStart").put("transferId", transferId)
                .put("name", name).put("mime", mime).put("size", size).put("room", room).put("ttl", 6)
            val sent = broadcast(packet) > 0
            if (!sent) emit("fileTransferError", JSONObject().put("name", name).put("reason", "Could not send the file to a connected phone.").toString())
            return sent
        }

        @JavascriptInterface
        fun sendFileChunk(transferId: String, index: Int, base64: String): Boolean {
            val packet = JSONObject().put("id", "$transferId:chunk:$index").put("type", "fileChunk").put("transferId", transferId)
                .put("index", index).put("data", base64).put("ttl", 6)
            val sent = broadcast(packet) > 0
            if (!sent) emit("fileTransferError", JSONObject().put("name", "Attachment").put("reason", "Bluetooth connection was lost during transfer.").toString())
            else emit("fileSendProgress", JSONObject().put("transferId", transferId).put("index", index).toString())
            return sent
        }

        @JavascriptInterface
        fun endFileTransfer(transferId: String, name: String): Boolean {
            val packet = JSONObject().put("id", "$transferId:end").put("type", "fileEnd").put("transferId", transferId)
                .put("name", name).put("ttl", 6)
            val sent = broadcast(packet) > 0
            if (!sent) emit("fileTransferError", JSONObject().put("name", name).put("reason", "Could not finish sending the attachment.").toString())
            else emit("fileSendComplete", JSONObject().put("transferId", transferId).put("name", name).toString())
            return sent
        }

        @JavascriptInterface
        fun openReceivedFile(uri: String) {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(uri), "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Open attachment"))
                } catch (e: Exception) {
                    emit("error", "Could not open attachment: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }

        @JavascriptInterface
        fun sendFile(name: String, mime: String, base64: String, room: String) {
            if (peers.isEmpty()) {
                emit("error", "No Bluetooth peer is connected. Connect first, then send a file.")
                return
            }
                        val packet = JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("type", "file")
                .put("from", "me")
                .put("fromName", localDisplayName)
                .put("room", room)
                .put("name", name)
                .put("mime", mime)
                .put("data", base64)
                .put("ttl", 6)
                .put("createdAt", System.currentTimeMillis())
            emit("outgoing", packet.toString())
            broadcast(packet)
        }

        @JavascriptInterface
        fun status(): String = JSONObject()
            .put("device", try { adapter?.name ?: "Android" } catch (_: Exception) { "Android" })
            .put("connected", peers.size)
            .toString()
    }

    inner class Peer(val socket: BluetoothSocket, val address: String) {
        @Synchronized
        fun send(json: JSONObject): Boolean {
            return try {
                val output = socket.outputStream
                output.write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(receiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        peers.values.forEach { try { it.socket.close() } catch (_: Exception) {} }
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
