package com.example.seamless

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

/** A file picked by the user, resolved once (name/size lookups are slow ContentResolver queries). */
data class PickedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    /** False for pipe-like sources (e.g. some cloud providers) that can't be opened at an offset. */
    val seekable: Boolean = true,
)

sealed class SendState {
    object Idle : SendState()
    object Running : SendState()
    data class Done(val count: Int, val summary: String = "") : SendState()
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

    private const val IO_BUFFER = 1024 * 1024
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
    val sendSpeed = MutableStateFlow("")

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
    @Volatile private var activeFastSender: FastProtocol.Sender? = null

    private var receiveJob: Job? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var fastServerSocket: ServerSocket? = null
    private val incomingSockets = Collections.synchronizedSet(HashSet<Socket>())
    private val activeIncoming = AtomicInteger(0)
    private val receivedThisSession = AtomicInteger(0)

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

    @Volatile private var currentSendToken: String? = null

    /** True if [token] identifies the send this process is running / just finished. */
    fun isCurrentSend(token: String) = token == currentSendToken

    /**
     * Starts the send identified by [token] (one token per Sending screen, kept across
     * Activity re-creation). Calling it again with the same token does nothing, so a
     * re-created screen re-attaches instead of restarting the transfer. A different,
     * previous send that is still winding down is stopped and awaited first.
     */
    suspend fun startSending(token: String, targetIp: String, targetName: String, files: List<PickedFile>) {
        if (token == currentSendToken) return
        sendJob?.let { previous ->
            cancelSending()
            previous.join()
        }
        currentSendToken = token
        sendState.value = SendState.Running
        overallProgress.value = 0f
        sendSpeed.value = ""
        fileProgress.value = List(files.size) { 0f }
        val title = "Sending to $targetName"
        notice.value = Notice(true, title, "Connecting…", 0)
        updateService()

        sendJob = scope.launch {
            val totalBytes = files.sumOf { it.size }
            val perFile = AtomicLongArray(files.size)
            val sentTotal = AtomicLong(0)
            val lastUi = AtomicLong(0)
            val start = SystemClock.elapsedRealtime()

            fun publish(force: Boolean = false) {
                val now = SystemClock.uptimeMillis()
                val prev = lastUi.get()
                if (!force && (now - prev < UI_UPDATE_MS || !lastUi.compareAndSet(prev, now))) return
                val sent = sentTotal.get()
                val overall = if (totalBytes > 0) sent.toFloat() / totalBytes else 1f
                fileProgress.value = files.indices.map { i ->
                    if (files[i].size > 0) perFile.get(i).toFloat() / files[i].size else 1f
                }
                overallProgress.value = overall
                val speed = formatSpeed(sent, SystemClock.elapsedRealtime() - start)
                sendSpeed.value = speed
                if (sendJob?.isCancelled != true) notice.value = Notice(
                    true, title,
                    "${formatSize(sent)} of ${formatSize(totalBytes)}  •  $speed",
                    (overall * 100).toInt(),
                )
            }
            val onBytes = { index: Int, n: Long ->
                perFile.addAndGet(index, n)
                sentTotal.addAndGet(n)
                publish()
            }

            try {
                val sender = FastProtocol.Sender(
                    host = targetIp,
                    files = files.map { FastProtocol.FileInfo(sanitizeFileName(it.name), it.size, it.seekable) },
                    openAt = { i, offset -> openAt(files[i].uri, offset) },
                    onBytes = onBytes,
                )
                // Registered before the (blocking) probe so a Cancel during the probe is honoured.
                activeFastSender = sender
                val fast = FastProtocol.probe(targetIp)
                ensureActive()
                if (fast) {
                    // Receiver speaks the parallel protocol.
                    sender.run()
                } else {
                    sendLegacy(targetIp, files, onBytes)
                }
                publish(force = true)
                val elapsed = SystemClock.elapsedRealtime() - start
                val summary = "${formatSize(totalBytes)} in ${"%.1f".format(elapsed / 1000.0)} s " +
                    "(${formatSpeed(totalBytes, elapsed)})"
                sendState.value = SendState.Done(files.size, summary)
                val what = if (files.size == 1) files[0].name else "${files.size} files"
                TransferService.postCompleted(app, sending = true, "Sent to $targetName", "$what • $summary")
            } catch (e: Exception) {
                if (e is CancellationException || e is FastProtocol.CancelledException || !isActive) {
                    sendState.value = SendState.Cancelled
                } else {
                    val msg = e.message ?: "Unknown error"
                    sendState.value = SendState.Failed(msg)
                    TransferService.postCompleted(app, sending = true, "Sending to $targetName failed", msg)
                }
            } finally {
                activeSendSocket = null
                activeFastSender = null
                sendJob = null
                updateService()
            }
        }
    }

    /** Original protocol (one connection per file, port 5001) for older receivers. */
    private suspend fun sendLegacy(targetIp: String, files: List<PickedFile>, onBytes: (Int, Long) -> Unit) {
        val buffer = ByteArray(IO_BUFFER)
        files.forEachIndexed { index, file ->
            currentCoroutineContext().ensureActive()
            Socket().use { socket ->
                activeSendSocket = socket
                socket.connect(InetSocketAddress(targetIp, TCP_PORT), 5000)
                socket.soTimeout = 15000
                val out = socket.getOutputStream()
                out.write("${sanitizeFileName(file.name)}$SEPARATOR${file.size}\n".toByteArray(Charsets.UTF_8))
                val input = app.contentResolver.openInputStream(file.uri)
                    ?: throw IOException("Cannot open ${file.name}")
                input.use { stream ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = stream.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        onBytes(index, n.toLong())
                    }
                }
                out.flush()
            }
        }
    }

    /** Open a picked file positioned at [offset] (needed for parallel chunks). */
    private fun openAt(uri: Uri, offset: Long): InputStream {
        val resolver = app.contentResolver
        if (offset == 0L) return resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
        try {
            val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open file")
            val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
            try {
                stream.channel.position(offset)
                return stream
            } catch (e: Exception) {
                stream.close()
                throw e
            }
        } catch (_: Exception) {
            // Not seekable (some cloud/document providers): skip forward instead.
            val stream = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            var left = offset
            while (left > 0) {
                val skipped = stream.skip(left)
                if (skipped > 0) left -= skipped
                else if (stream.read() >= 0) left -= 1
                else { stream.close(); throw IOException("File is shorter than expected") }
            }
            return stream
        }
    }

    fun cancelSending() {
        sendJob?.cancel()
        activeFastSender?.cancel()
        try { activeSendSocket?.close() } catch (_: Exception) { } // unblock a pending write
    }

    /** Call after the UI has reacted to a finished send. */
    fun acknowledgeSend() {
        if (sendState.value.isFinished) sendState.value = SendState.Idle
    }

    // =====================================================================
    // Receiving
    // =====================================================================

    private val receiveLock = Any()
    private val fileNameLock = Any()
    private val serviceLock = Any()

    fun startReceiving() {
        synchronized(receiveLock) {
            if (isReceiving.value) return
            isReceiving.value = true
            receivedThisSession.set(0)
            receiveProgress.value = 0f
            transferStatus.value = "Standing by..."
            acquireDiscoveryLock()
            setReadyNotice()
            updateService()

            receiveJob = scope.launch {
                val legacyServer = openServer(TCP_PORT) ?: run { stopReceiving(); return@launch }
                val fastServer = openServer(FastProtocol.PORT) // optional: old senders only need 5001
                serverSocket = legacyServer
                fastServerSocket = fastServer
                // stopReceiving() may have run while we were binding (before these fields were
                // set), in which case nobody else would close the sockets.
                if (!isActive) {
                    try { legacyServer.close() } catch (_: Exception) { }
                    try { fastServer?.close() } catch (_: Exception) { }
                    return@launch
                }

                launch { // announce ourselves
                    while (isActive) {
                        sendBroadcast("HERE:$username")
                        delay(2000)
                    }
                }
                launch { backgroundIdleWatchdog() }
                if (fastServer != null) {
                    launch { acceptLoop(fastServer) { fastReceiver.handleConnection(it) } }
                }
                acceptLoop(legacyServer) { handleIncoming(it) }
            }
        }
    }

    private fun openServer(port: Int): ServerSocket? = try {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port), 16)
        }
    } catch (e: Exception) {
        addLog("⚠ Could not open port $port: ${e.message}")
        null
    }

    private suspend fun acceptLoop(server: ServerSocket, handler: (Socket) -> Unit) = coroutineScope {
        try {
            while (isActive) {
                val client = server.accept()
                launch {
                    activeIncoming.incrementAndGet()
                    incomingSockets.add(client)
                    try {
                        handler(client)
                    } finally {
                        try { client.close() } catch (_: Exception) { }
                        incomingSockets.remove(client)
                        if (activeIncoming.decrementAndGet() == 0 && isReceiving.value) setReadyNotice()
                    }
                }
            }
        } catch (_: Exception) {
            // server socket closed by stopReceiving()
        } finally {
            try { server.close() } catch (_: Exception) { }
        }
    }

    fun stopReceiving() {
        synchronized(receiveLock) {
            if (!isReceiving.value) return
            isReceiving.value = false
            receiveJob?.cancel()
            receiveJob = null
            try { serverSocket?.close() } catch (_: Exception) { }
            try { fastServerSocket?.close() } catch (_: Exception) { }
            serverSocket = null
            fastServerSocket = null
            synchronized(incomingSockets) {
                incomingSockets.forEach { try { it.close() } catch (_: Exception) { } }
                incomingSockets.clear()
            }
        }
        // Outside receiveLock: abortAll() takes the receiver's session locks, which receiver
        // threads hold while creating files — never hold both in opposite order.
        fastReceiver.abortAll()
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
        // otherwise the background watchdog stops receive mode once the transfer is done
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
            val limit = if (receivedThisSession.get() > 0) BG_STOP_AFTER_TRANSFER_MS else BG_STOP_WHILE_WAITING_MS
            if (now - idleSince >= limit) {
                stopReceiving()
                return
            }
        }
    }

    private fun setReadyNotice() {
        val received = receivedThisSession.get()
        val text = if (received > 0) {
            "Received $received file(s) • visible as $username"
        } else {
            "Visible as $username"
        }
        notice.value = Notice(false, "Ready to receive files", text, -1)
    }

    // ---- Parallel (v2) receiving ----

    private val rxLastUi = AtomicLong(0)
    @Volatile private var rxSession = ""
    @Volatile private var rxSessionStart = 0L

    private val fastReceiver by lazy {
        FastProtocol.Receiver(
            openSink = { name, _ -> openSink(sanitizeFileName(name)) },
            keepGoing = { isReceiving.value },
            listener = object : FastProtocol.Listener {
                override fun onFileStarted(name: String, size: Long) {
                    addLog("↓ Incoming: ${sanitizeFileName(name)} (${formatSize(size)})")
                }

                override fun onBytes(session: String, bytes: Long, sessionReceived: Long, sessionTotal: Long, currentName: String) {
                    if (session != rxSession) {
                        rxSession = session
                        rxSessionStart = SystemClock.elapsedRealtime()
                    }
                    val done = sessionReceived >= sessionTotal
                    val now = SystemClock.uptimeMillis()
                    val prev = rxLastUi.get()
                    if (!done && (now - prev < UI_UPDATE_MS || !rxLastUi.compareAndSet(prev, now))) return
                    val elapsed = SystemClock.elapsedRealtime() - rxSessionStart
                    val p = if (sessionTotal > 0) sessionReceived.toFloat() / sessionTotal else 1f
                    val pct = (p * 100).toInt()
                    val speed = formatSpeed(sessionReceived, elapsed)
                    receiveProgress.value = p
                    if (done) {
                        transferStatus.value = "Transfer Complete — ${formatSize(sessionTotal)} in " +
                            "${"%.1f".format(elapsed / 1000.0)} s ($speed)"
                    } else {
                        transferStatus.value = "Receiving: $pct%  •  $speed"
                        if (isReceiving.value) notice.value = Notice(false, "Receiving $currentName", "$pct%  •  $speed", pct)
                    }
                }

                override fun onFileSaved(displayName: String) {
                    receivedThisSession.incrementAndGet()
                    addLog("✓ Saved to Downloads: $displayName")
                    TransferService.postCompleted(app, sending = false, "File received", "$displayName saved to Downloads")
                }

                override fun onError(message: String) {
                    addLog("⚠ Error: $message")
                    transferStatus.value = "Transfer failed"
                }
            },
        )
    }

    // ---- Original (v1) receiving: one file per connection on port 5001 ----

    private fun handleIncoming(client: Socket) {
        var sink: FastProtocol.Sink? = null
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
            if (isReceiving.value) notice.value = Notice(false, "Receiving $name", "0% of ${formatSize(size)}", 0)

            val target = openSink(name)
            sink = target
            var received = 0L
            var lastUi = 0L
            val start = SystemClock.elapsedRealtime()
            val buffer = ByteArray(IO_BUFFER)
            while (received < size && isReceiving.value) {
                val want = minOf(buffer.size.toLong(), size - received).toInt()
                val n = input.read(buffer, 0, want)
                if (n < 0) break
                target.write(received, buffer, 0, n)
                received += n

                val now = SystemClock.uptimeMillis()
                if (now - lastUi >= UI_UPDATE_MS) {
                    lastUi = now
                    val p = received.toFloat() / size
                    val pct = (p * 100).toInt()
                    val speed = formatSpeed(received, SystemClock.elapsedRealtime() - start)
                    receiveProgress.value = p
                    transferStatus.value = "Receiving $name: $pct%  •  $speed"
                    if (isReceiving.value) notice.value = Notice(false, "Receiving $name", "$pct%  •  $speed", pct)
                }
            }
            if (!isReceiving.value) throw CancellationException("Receiving stopped")
            if (received < size) throw IOException("Connection closed before the file was complete")

            target.commit()
            sink = null
            receivedThisSession.incrementAndGet()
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

    /**
     * A random-access file in Downloads. Writes are positional, so several parallel
     * connections can fill different parts of the same file.
     */
    private fun openSink(name: String): FastProtocol.Sink {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Scoped storage: no permission needed, and duplicates get " (1)" etc. automatically.
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeTypeFor(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            var uri = try { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null }
            if (uri == null && name.startsWith(".")) {
                // Some devices refuse hidden (dot-prefixed) names in Downloads.
                values.put(MediaStore.Downloads.DISPLAY_NAME, "_" + name.drop(1))
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            }
            if (uri == null) throw IOException("Could not create file in Downloads")
            val pfd = try {
                resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Could not open file in Downloads")
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            val displayName = try {
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (_: Exception) { null } ?: name
            // AutoCloseOutputStream owns the descriptor: closing the channel closes it exactly
            // once (closing both a FileOutputStream(fd) and the pfd would double-close the fd).
            val channel = ParcelFileDescriptor.AutoCloseOutputStream(pfd).channel
            return ChannelSink(
                channel, displayName,
                close = { },
                onCommit = {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                },
                onAbort = { resolver.delete(uri, null, null) },
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val file = synchronized(fileNameLock) { uniqueFile(dir, name).also { it.createNewFile() } }
            val raf = RandomAccessFile(file, "rw")
            return ChannelSink(
                raf.channel, file.name,
                close = { raf.close() },
                onCommit = { MediaScannerConnection.scanFile(app, arrayOf(file.absolutePath), null, null) },
                onAbort = { file.delete() },
            )
        }
    }

    private class ChannelSink(
        private val channel: FileChannel,
        override val displayName: String,
        private val close: () -> Unit,
        private val onCommit: () -> Unit,
        private val onAbort: () -> Unit,
    ) : FastProtocol.Sink {
        private val closed = AtomicBoolean(false)

        override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
            val bb = ByteBuffer.wrap(buffer, offset, length)
            var pos = position
            while (bb.hasRemaining()) pos += channel.write(bb, pos)
        }

        private fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                try { channel.close() } catch (_: Exception) { }
                try { close() } catch (_: Exception) { }
            }
        }

        override fun commit() {
            closeOnce()
            onCommit()
        }

        override fun abort() {
            closeOnce()
            try { onAbort() } catch (_: Exception) { }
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
        synchronized(serviceLock) {
            val needed = sendJob?.isActive == true || sendState.value == SendState.Running || isReceiving.value
            // Prefer showing an active send over the receive "waiting" notice.
            if (!needed) notice.value = null
            else if (sendState.value != SendState.Running && isReceiving.value && activeIncoming.get() == 0) setReadyNotice()

            val wasNeeded = _serviceNeeded.value
            _serviceNeeded.value = needed
            if (needed && !wasNeeded) TransferService.start(app)
        }
    }

    private fun addLog(msg: String) {
        logs.update { (it + msg).takeLast(MAX_LOG_LINES) }
    }

    /** Strip paths and characters that would break the header or escape the Downloads folder. */
    /**
     * Keep the sender's file name where possible. The folder part is dropped (so files can't
     * escape Downloads) and characters Android's shared storage rejects become '_'.
     */
    fun sanitizeFileName(raw: String): String {
        var name = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(SEPARATOR, "_")
            .filter { it >= ' ' }
            .map { if (it in "<>:\"|?*") '_' else it }
            .joinToString("")
            .trim()
        if (name.trim('.').isEmpty()) return "received_file" // empty, "." or ".."
        if (name.length > 200) { // shorten but keep the extension
            val ext = name.substringAfterLast('.', "")
            val stem = name.substringBeforeLast('.', name)
            name = if (ext.isNotEmpty() && stem.isNotEmpty() && ext.length <= 20) {
                stem.take(200 - ext.length - 1) + "." + ext
            } else name.take(200)
        }
        return name
    }

    fun formatSpeed(bytes: Long, elapsedMs: Long): String {
        if (elapsedMs <= 0) return ""
        return "%.1f MB/s".format(bytes / (1024.0 * 1024.0) / (elapsedMs / 1000.0))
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
        // Pipes/streams report statSize = -1; only real files can be read from an offset.
        val seekable = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize >= 0 } ?: false
        } catch (_: Exception) { false }
        return PickedFile(uri, finalName, size, seekable)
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
