package com.example.seamless

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** A file picked by the user, resolved once (name/size lookups are slow ContentResolver queries). */
data class PickedFile(val uri: Uri, val name: String, val size: Long)

sealed class SendState {
    object Idle : SendState()
    object Running : SendState()
    data class Done(val count: Int) : SendState()
    data class Failed(val message: String) : SendState()
    object Cancelled : SendState()

    val isFinished get() = this is Done || this is Failed || this is Cancelled
}

/** What the ongoing (foreground-service) notification should show. */
data class Notice(
    val sending: Boolean,
    val title: String,
    val text: String,
    /** 0..100, or -1 for "no progress bar" (e.g. waiting for a sender). */
    val progress: Int,
)

object TransferManager {
    // Wire protocol — unchanged so old and new desktop/Android builds stay compatible.
    const val UDP_PORT = 5000
    const val TCP_PORT = 5001
    const val SEPARATOR = "<SEPARATOR>"

    private const val IO_BUFFER = 512 * 1024
    private const val UI_UPDATE_MS = 100L
    /** In the background, stop receive mode this long after the last file finished. */
    private const val BG_STOP_AFTER_TRANSFER_MS = 5_000L
    /** In the background, stop receive mode if nothing arrives for this long. */
    private const val BG_STOP_WHILE_WAITING_MS = 5 * 60_000L
    private const val MAX_LOG_LINES = 200

    var username = "User_${System.currentTimeMillis() % 10000}"
    val peers = MutableStateFlow<Map<String, String>>(emptyMap())

    // ---- Send state ----
    val sendState = MutableStateFlow<SendState>(SendState.Idle)
    val overallProgress = MutableStateFlow(0f)
    val fileProgress = MutableStateFlow<List<Float>>(emptyList())

    // ---- Receive state ----
    val isReceiving = MutableStateFlow(false)
    val receiveProgress = MutableStateFlow(0f)
    val transferStatus = MutableStateFlow("Standing by...")
    val logs = MutableStateFlow<List<String>>(emptyList())

    // ---- Service / notification state ----
    private val _serviceNeeded = MutableStateFlow(false)
    val serviceNeeded: StateFlow<Boolean> = _serviceNeeded.asStateFlow()
    val notice = MutableStateFlow<Notice?>(null)

    @Volatile var appInForeground = false

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var app: Context
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var localIps: Set<String> = emptySet()

    private var sendJob: Job? = null
    @Volatile private var activeSendSocket: Socket? = null

    private var receiveJob: Job? = null
    @Volatile private var serverSocket: ServerSocket? = null
    private val incomingSockets = Collections.synchronizedSet(HashSet<Socket>())
    private val activeIncoming = AtomicInteger(0)
    @Volatile private var receivedThisSession = 0

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Many Wi-Fi drivers drop broadcast packets unless a multicast lock is held,
        // which made discovery slow or flaky.
        multicastLock = wifi.createMulticastLock("Seamless::Discovery").apply { setReferenceCounted(true) }
        startUdpListener()
    }

    // =====================================================================
    // Discovery
    // =====================================================================

    fun acquireDiscoveryLock() {
        try { multicastLock?.acquire() } catch (_: Exception) { }
    }

    fun releaseDiscoveryLock() {
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) { }
    }

    fun scanNetwork() {
        peers.value = emptyMap()
        scope.launch {
            // A few retries: a single UDP packet is easily lost on Wi-Fi.
            repeat(3) {
                sendBroadcast("DISCOVER:$username")
                delay(400)
            }
        }
    }

    private fun startUdpListener() {
        scope.launch {
            while (isActive) {
                try {
                    val socket = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(UDP_PORT))
                    }
                    udpSocket = socket
                    val buffer = ByteArray(1024)
                    while (isActive) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val ip = packet.address?.hostAddress ?: continue
                        if (ip in localIps) continue // our own broadcast echoed back

                        if (msg.startsWith("HERE:")) {
                            val name = msg.substringAfter(":")
                            peers.update { it + (ip to name) }
                        } else if (msg.startsWith("DISCOVER") && isReceiving.value) {
                            val reply = "HERE:$username".toByteArray(Charsets.UTF_8)
                            socket.send(DatagramPacket(reply, reply.size, packet.address, UDP_PORT))
                        }
                    }
                } catch (e: Exception) {
                    udpSocket?.close()
                    udpSocket = null
                    delay(2000) // e.g. port busy — retry
                }
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        val ips = HashSet<String>()
        try {
            for (intf in NetworkInterface.getNetworkInterfaces()) {
                if (!intf.isUp || intf.isLoopback) continue
                for (ia in intf.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address) {
                        addr.hostAddress?.let { ips.add(it) }
                        ia.broadcast?.let { out.add(it) } // subnet broadcast, e.g. 192.168.1.255
                    }
                }
            }
        } catch (_: Exception) { }
        localIps = ips
        try { out.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) { }
        return out.toList()
    }

    private fun sendBroadcast(message: String) {
        val data = message.toByteArray(Charsets.UTF_8)
        val bound = udpSocket
        for (addr in broadcastAddresses()) {
            try {
                if (bound != null) {
                    bound.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                } else {
                    DatagramSocket().use {
                        it.broadcast = true
                        it.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                    }
                }
            } catch (_: Exception) { }
        }
    }

    // =====================================================================
    // Sending
    // =====================================================================

    /** Starts sending. Sets [sendState] to Running synchronously. */
    fun startSending(targetIp: String, targetName: String, files: List<PickedFile>) {
        if (sendJob?.isActive == true) return
        sendState.value = SendState.Running
        overallProgress.value = 0f
        fileProgress.value = List(files.size) { 0f }
        val title = "Sending to $targetName"
        notice.value = Notice(true, title, "Connecting…", 0)
        updateService()

        sendJob = scope.launch {
            val totalBytes = files.sumOf { it.size }.coerceAtLeast(1L)
            val progress = FloatArray(files.size)
            var sentTotal = 0L
            var lastUi = 0L
            val buffer = ByteArray(IO_BUFFER)

            fun publish(index: Int, force: Boolean = false) {
                val now = SystemClock.uptimeMillis()
                if (!force && now - lastUi < UI_UPDATE_MS) return
                lastUi = now
                val overall = sentTotal.toFloat() / totalBytes
                fileProgress.value = progress.toList()
                overallProgress.value = overall
                notice.value = Notice(
                    true, title,
                    "${files[index].name} (${index + 1}/${files.size})",
                    (overall * 100).toInt(),
                )
            }

            try {
                files.forEachIndexed { index, file ->
                    ensureActive()
                    Socket().use { socket ->
                        activeSendSocket = socket
                        socket.connect(InetSocketAddress(targetIp, TCP_PORT), 5000)
                        socket.soTimeout = 15000
                        val out = socket.getOutputStream()
                        out.write("${sanitizeFileName(file.name)}$SEPARATOR${file.size}\n".toByteArray(Charsets.UTF_8))

                        val input = app.contentResolver.openInputStream(file.uri)
                            ?: throw IOException("Cannot open ${file.name}")
                        input.use { stream ->
                            var fileSent = 0L
                            while (true) {
                                ensureActive()
                                val n = stream.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                fileSent += n
                                sentTotal += n
                                progress[index] = if (file.size > 0) fileSent.toFloat() / file.size else 1f
                                publish(index)
                            }
                        }
                        out.flush()
                    }
                    progress[index] = 1f
                    publish(index, force = true)
                }
                sendState.value = SendState.Done(files.size)
                val what = if (files.size == 1) files[0].name else "${files.size} files"
                TransferService.postCompleted(app, sending = true, "Sent to $targetName", what)
            } catch (e: CancellationException) {
                sendState.value = SendState.Cancelled
            } catch (e: Exception) {
                if (!isActive) {
                    sendState.value = SendState.Cancelled
                } else {
                    val msg = e.message ?: "Unknown error"
                    sendState.value = SendState.Failed(msg)
                    TransferService.postCompleted(app, sending = true, "Sending to $targetName failed", msg)
                }
            } finally {
                activeSendSocket = null
                sendJob = null
                updateService()
            }
        }
    }

    fun cancelSending() {
        sendJob?.cancel()
        try { activeSendSocket?.close() } catch (_: Exception) { } // unblock a pending write
    }

    /** Call after the UI has reacted to a finished send. */
    fun acknowledgeSend() {
        if (sendState.value.isFinished) sendState.value = SendState.Idle
    }

    // =====================================================================
    // Receiving
    // =====================================================================

    @Synchronized
    fun startReceiving() {
        if (isReceiving.value) return
        isReceiving.value = true
        receivedThisSession = 0
        receiveProgress.value = 0f
        transferStatus.value = "Standing by..."
        acquireDiscoveryLock()
        setReadyNotice()
        updateService()

        receiveJob = scope.launch {
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TCP_PORT))
                }
            } catch (e: Exception) {
                addLog("⚠ Could not open port $TCP_PORT: ${e.message}")
                stopReceiving()
                return@launch
            }
            serverSocket = server

            launch { // announce ourselves
                while (isActive) {
                    sendBroadcast("HERE:$username")
                    delay(2000)
                }
            }
            launch { backgroundIdleWatchdog() }

            try {
                while (isActive) {
                    val client = server.accept()
                    launch { handleIncoming(client) }
                }
            } catch (_: Exception) {
                // server socket closed by stopReceiving()
            } finally {
                try { server.close() } catch (_: Exception) { }
            }
        }
    }

    @Synchronized
    fun stopReceiving() {
        if (!isReceiving.value) return
        isReceiving.value = false
        receiveJob?.cancel()
        receiveJob = null
        try { serverSocket?.close() } catch (_: Exception) { }
        serverSocket = null
        synchronized(incomingSockets) {
            incomingSockets.forEach { try { it.close() } catch (_: Exception) { } }
            incomingSockets.clear()
        }
        releaseDiscoveryLock()
        updateService()
    }

    /** Stops everything — used by the notification's Stop/Cancel button. */
    fun stopAll() {
        cancelSending()
        stopReceiving()
    }

    /** User swiped the app away: stop idle receive mode, but let active transfers finish. */
    fun onTaskRemoved() {
        appInForeground = false
        if (activeIncoming.get() == 0) stopReceiving()
    }

    private suspend fun backgroundIdleWatchdog() {
        var idleSince = SystemClock.elapsedRealtime()
        while (true) {
            delay(1000)
            val now = SystemClock.elapsedRealtime()
            if (appInForeground || activeIncoming.get() > 0) {
                idleSince = now
                continue
            }
            val limit = if (receivedThisSession > 0) BG_STOP_AFTER_TRANSFER_MS else BG_STOP_WHILE_WAITING_MS
            if (now - idleSince >= limit) {
                stopReceiving()
                return
            }
        }
    }

    private fun setReadyNotice() {
        val text = if (receivedThisSession > 0) {
            "Received $receivedThisSession file(s) • visible as $username"
        } else {
            "Visible as $username"
        }
        notice.value = Notice(false, "Ready to receive files", text, -1)
    }

    private fun handleIncoming(client: Socket) {
        activeIncoming.incrementAndGet()
        incomingSockets.add(client)
        var sink: Sink? = null
        var name = "file"
        try {
            client.soTimeout = 15000
            val input = BufferedInputStream(client.getInputStream(), IO_BUFFER)
            val header = readHeader(input) ?: return
            val parts = header.split(SEPARATOR)
            if (parts.size != 2) return
            name = sanitizeFileName(parts[0])
            val size = parts[1].trim().toLongOrNull() ?: return

            addLog("↓ Incoming: $name (${formatSize(size)})")
            receiveProgress.value = 0f
            transferStatus.value = "Receiving $name: 0%"
            notice.value = Notice(false, "Receiving $name", "0% of ${formatSize(size)}", 0)

            val target = openSink(name)
            sink = target
            var received = 0L
            var lastUi = 0L
            val buffer = ByteArray(IO_BUFFER)
            // Big buffered writes: Android 11+ storage goes through FUSE, where small writes are very slow.
            BufferedOutputStream(target.stream, IO_BUFFER).use { out ->
                while (received < size && isReceiving.value) {
                    val want = minOf(buffer.size.toLong(), size - received).toInt()
                    val n = input.read(buffer, 0, want)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    received += n

                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= UI_UPDATE_MS) {
                        lastUi = now
                        val p = received.toFloat() / size
                        val pct = (p * 100).toInt()
                        receiveProgress.value = p
                        transferStatus.value = "Receiving $name: $pct%"
                        notice.value = Notice(false, "Receiving $name", "$pct% of ${formatSize(size)}", pct)
                    }
                }
            }
            if (!isReceiving.value) throw CancellationException("Receiving stopped")
            if (received < size) throw IOException("Connection closed before the file was complete")

            target.commit()
            sink = null
            receivedThisSession++
            receiveProgress.value = 1f
            transferStatus.value = "Transfer Complete"
            addLog("✓ Saved to Downloads: ${target.displayName}")
            TransferService.postCompleted(app, sending = false, "File received", "${target.displayName} saved to Downloads")
        } catch (e: Exception) {
            if (isReceiving.value) {
                addLog("⚠ Error receiving $name: ${e.message}")
                transferStatus.value = "Transfer failed"
            }
        } finally {
            sink?.abort()
            try { client.close() } catch (_: Exception) { }
            incomingSockets.remove(client)
            if (activeIncoming.decrementAndGet() == 0 && isReceiving.value) setReadyNotice()
        }
    }

    private fun readHeader(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream(128)
        while (bytes.size() < 4096) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) return bytes.toString("UTF-8")
            bytes.write(b)
        }
        return null
    }

    // ---- Where received files go ----

    private class Sink(
        val stream: OutputStream,
        val displayName: String,
        private val onCommit: () -> Unit,
        private val onAbort: () -> Unit,
    ) {
        fun commit() = onCommit()
        fun abort() {
            try { stream.close() } catch (_: Exception) { }
            try { onAbort() } catch (_: Exception) { }
        }
    }

    private fun openSink(name: String): Sink {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Scoped storage: no permission needed, and duplicates get " (1)" etc. automatically.
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeTypeFor(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create file in Downloads")
            val stream = resolver.openOutputStream(uri, "w")
                ?: run { resolver.delete(uri, null, null); throw IOException("Could not open file in Downloads") }
            val displayName = try {
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (_: Exception) { null } ?: name
            return Sink(
                stream, displayName,
                onCommit = {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                },
                onAbort = { resolver.delete(uri, null, null) },
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val file = uniqueFile(dir, name)
            return Sink(
                FileOutputStream(file), file.name,
                onCommit = { MediaScannerConnection.scanFile(app, arrayOf(file.absolutePath), null, null) },
                onAbort = { file.delete() },
            )
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (file.exists()) file = File(dir, "$base ($i)$ext").also { i++ }
        return file
    }

    private fun mimeTypeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    private fun updateService() {
        val needed = sendJob?.isActive == true || sendState.value == SendState.Running || isReceiving.value
        // Prefer showing an active send over the receive "waiting" notice.
        if (!needed) notice.value = null
        else if (sendState.value != SendState.Running && isReceiving.value && activeIncoming.get() == 0) setReadyNotice()

        val wasNeeded = _serviceNeeded.value
        _serviceNeeded.value = needed
        if (needed && !wasNeeded) TransferService.start(app)
    }

    private fun addLog(msg: String) {
        logs.update { (it + msg).takeLast(MAX_LOG_LINES) }
    }

    /** Strip paths and characters that would break the header or escape the Downloads folder. */
    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base
            .replace(SEPARATOR, "_")
            .filter { it >= ' ' && it !in "<>:\"|?*" }
            .trim()
            .trimStart('.')
            .take(200)
        return cleaned.ifEmpty { "received_file" }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1L shl 20 -> "%.2f MB".format(bytes / (1024.0 * 1024))
        bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    /** Resolve name and size with a single query (run off the main thread). */
    fun resolveFile(context: Context, uri: Uri): PickedFile {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) { }
        if (size < 0) {
            size = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) { -1L }
        }
        if (size < 0) {
            // Last resort: count the bytes so the header is correct.
            size = try {
                context.contentResolver.openInputStream(uri)?.use { s ->
                    val buf = ByteArray(IO_BUFFER); var total = 0L
                    while (true) { val n = s.read(buf); if (n < 0) break; total += n }
                    total
                } ?: 0L
            } catch (_: Exception) { 0L }
        }
        val finalName = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return PickedFile(uri, finalName, size)
    }

    fun getLocalIps(): List<String> {
        val result = mutableListOf<String>()
        try {
            for (intf in NetworkInterface.getNetworkInterfaces()) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        } catch (_: Exception) { }
        return result.ifEmpty { listOf("127.0.0.1") }
    }
}
