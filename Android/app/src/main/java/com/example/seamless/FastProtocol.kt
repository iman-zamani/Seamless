package com.example.seamless

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Seamless "v2" transfer protocol — parallel and persistent.
 *
 * Why: a single TCP connection over Wi-Fi rarely fills the link (Android caps the
 * per-connection send buffer, and every lost packet stalls the whole stream), and
 * opening a new connection per file is slow for many small files. v2 uses
 * [STREAMS] connections that stay open for the whole send and pull work from a
 * shared queue: small files are one job each, big files are split into [CHUNK]-sized
 * ranges that are written at their offset on the receiver.
 *
 * Wire format, on TCP [PORT] (the old one-file-per-connection protocol stays on 5001,
 * and senders fall back to it when nothing listens on [PORT]):
 *
 *   sender -> receiver, first:      {"v":2,"s":session,"c":fileCount,"t":totalBytes,"j":1}\n   ("join")
 *   receiver -> sender:             "OK\n"
 *   sender -> receiver, repeated:   <JSON job header>\n <exactly "l" bytes>
 *   receiver -> sender, per job:    "OK\n"  (after the bytes are written)  or  "ERR <reason>\n"
 *   sender closes the connection when it has no more jobs.
 *
 *   job header: {"v":2,"s":session,"i":fileIndex,"c":fileCount,"t":totalBytes,
 *                "n":fileName,"z":fileSize,"o":offset,"l":length}
 *
 * Every connection joins its session before taking any work, so the receiver always knows
 * how many connections belong to a transfer (a slow file open or a late connect can't make
 * the receiver think the sender went away).
 *
 * This file has no Android dependencies so it can be unit-tested on the JVM.
 */
object FastProtocol {
    const val PORT = 5002
    const val STREAMS = 4
    const val CHUNK = 16L * 1024 * 1024
    const val SPLIT_THRESHOLD = 32L * 1024 * 1024
    private const val IO_BUFFER = 1024 * 1024
    private const val MAX_HEADER = 16 * 1024
    /** Idle limit while waiting for the next header/ack (a slow file open on the sender is fine). */
    private const val READ_TIMEOUT_MS = 120_000
    /** After a session's last connection closes without finishing, wait this long, then discard. */
    private const val ABANDON_GRACE_MS = 5_000L

    /** [splittable] = the source can be opened at an offset cheaply (not a pipe/stream). */
    data class FileInfo(val name: String, val size: Long, val splittable: Boolean = true)
    data class Job(val fileIndex: Int, val offset: Long, val length: Long)

    fun planJobs(files: List<FileInfo>): List<Job> {
        val jobs = ArrayList<Job>()
        files.forEachIndexed { i, f ->
            if (f.size < SPLIT_THRESHOLD || !f.splittable) {
                jobs.add(Job(i, 0, f.size))
            } else {
                var off = 0L
                while (off < f.size) {
                    val len = minOf(CHUNK, f.size - off)
                    jobs.add(Job(i, off, len))
                    off += len
                }
            }
        }
        return jobs
    }

    /** Returns true if a v2 receiver is listening at [host]. */
    fun probe(host: String, timeoutMs: Int = 2000): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, PORT), timeoutMs); true }
    } catch (_: Exception) {
        false
    }

    // =====================================================================
    // Sender
    // =====================================================================

    class Sender(
        private val host: String,
        private val files: List<FileInfo>,
        /** Opens the file at [fileIndex], positioned at [offset]. */
        private val openAt: (fileIndex: Int, offset: Long) -> InputStream,
        /** Called (from worker threads) as bytes go out. */
        private val onBytes: (fileIndex: Int, bytes: Long) -> Unit,
        private val streams: Int = STREAMS,
    ) {
        private val cancelled = AtomicBoolean(false)
        private val sockets = Collections.synchronizedList(ArrayList<Socket>())

        fun cancel() {
            cancelled.set(true)
            synchronized(sockets) { sockets.forEach { try { it.close() } catch (_: Exception) { } } }
        }

        val isCancelled get() = cancelled.get()

        /** Blocks until everything is sent and acknowledged. Throws on failure or cancel. */
        fun run() {
            if (cancelled.get()) throw CancelledException()
            if (files.isEmpty()) return
            val session = UUID.randomUUID().toString().replace("-", "").take(16)
            val total = files.sumOf { it.size }
            val queue = ArrayDeque(planJobs(files))
            val error = AtomicReference<Throwable?>(null)
            val workerCount = minOf(streams, queue.size).coerceAtLeast(1)

            val workers = (0 until workerCount).map {
                Thread {
                    try {
                        worker(session, total, queue)
                    } catch (t: Throwable) {
                        if (error.compareAndSet(null, t)) cancelInternal()
                    }
                }.apply { name = "seamless-send-$it"; start() }
            }
            workers.forEach { it.join() }

            if (cancelled.get()) throw CancelledException()
            error.get()?.let { throw it }
        }

        private fun cancelInternal() {
            synchronized(sockets) { sockets.forEach { try { it.close() } catch (_: Exception) { } } }
        }

        private fun worker(session: String, total: Long, queue: ArrayDeque<Job>) {
            fun next(): Job? = synchronized(queue) { queue.removeFirstOrNull() }
            val socket = Socket()
            sockets.add(socket)
            try {
                socket.tcpNoDelay = true // headers/acks are tiny; don't let Nagle delay them
                socket.connect(InetSocketAddress(host, PORT), 5000)
                socket.soTimeout = READ_TIMEOUT_MS
                val out = socket.getOutputStream()
                val input = BufferedInputStream(socket.getInputStream(), 1024)
                fun awaitOk() {
                    val ack = readLine(input) ?: throw IOException("Receiver closed the connection")
                    if (ack != "OK") throw ReceiverError(ack.removePrefix("ERR").trim().ifEmpty { "Receiver error" })
                }

                // Join the session BEFORE taking a job: a connection that is slow to connect
                // never holds work, and one that is slow to open a file is already counted.
                val join = Json.encode(linkedMapOf("v" to 2, "s" to session, "c" to files.size, "t" to total, "j" to 1))
                out.write((join + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                awaitOk()

                val buffer = ByteArray(IO_BUFFER)
                while (true) {
                    if (cancelled.get()) throw CancelledException()
                    val job = next() ?: break
                    val f = files[job.fileIndex]
                    val header = Json.encode(
                        linkedMapOf(
                            "v" to 2, "s" to session, "i" to job.fileIndex, "c" to files.size,
                            "t" to total, "n" to f.name, "z" to f.size, "o" to job.offset, "l" to job.length,
                        )
                    ) + "\n"
                    // Open (and seek) the source before sending the header, so a slow open
                    // happens while the receiver is idle-waiting, not mid-job.
                    val src = if (job.length > 0) openAt(job.fileIndex, job.offset) else null
                    src.use {
                        out.write(header.toByteArray(Charsets.UTF_8))
                        var left = job.length
                        while (left > 0) {
                            if (cancelled.get()) throw CancelledException()
                            val n = src!!.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (n < 0) throw IOException("${f.name} is shorter than expected")
                            out.write(buffer, 0, n)
                            left -= n
                            onBytes(job.fileIndex, n.toLong())
                        }
                    }
                    out.flush()
                    awaitOk()
                }
            } finally {
                try { socket.close() } catch (_: Exception) { }
                sockets.remove(socket)
            }
        }
    }

    class ReceiverError(message: String) : IOException("Receiver: $message")
    class CancelledException : IOException("Cancelled")

    // =====================================================================
    // Receiver
    // =====================================================================

    /** Random-access destination for one received file. */
    interface Sink {
        val displayName: String
        fun write(position: Long, buffer: ByteArray, offset: Int, length: Int)
        fun commit()
        fun abort()
    }

    interface Listener {
        fun onFileStarted(name: String, size: Long) {}
        fun onBytes(session: String, bytes: Long, sessionReceived: Long, sessionTotal: Long, currentName: String) {}
        fun onFileSaved(displayName: String) {}
        fun onError(message: String) {}
    }

    private class FileState(val name: String, val size: Long, val sink: Sink) {
        val received = AtomicLong(0)
        @Volatile var done = false
    }

    private class Session(val id: String, val fileCount: Int, val total: Long) {
        val files = HashMap<Int, FileState>()
        val received = AtomicLong(0)
        val completedFiles = AtomicInteger(0)
        val activeConnections = AtomicInteger(0)
        @Volatile var failed = false
        val isComplete get() = completedFiles.get() >= fileCount
    }

    class Receiver(
        /** Create the destination for a new file. */
        private val openSink: (name: String, size: Long) -> Sink,
        private val listener: Listener,
        /** Return false to make in-flight transfers stop (e.g. receive mode turned off). */
        private val keepGoing: () -> Boolean = { true },
    ) {
        private val sessions = HashMap<String, Session>()
        /** Sessions that already failed: late chunks for them must be refused, not restarted. */
        private val failedIds = LinkedHashSet<String>()
        /** Sessions that finished: a spare late connection must not start a new session. */
        private val completedIds = LinkedHashSet<String>()

        /** Handles one connection until the sender closes it. Blocking. */
        fun handleConnection(socket: Socket) {
            var session: Session? = null
            try {
                socket.soTimeout = READ_TIMEOUT_MS
                socket.tcpNoDelay = true
                val input = BufferedInputStream(socket.getInputStream(), IO_BUFFER)
                val out = socket.getOutputStream()
                val buffer = ByteArray(IO_BUFFER)
                while (keepGoing()) {
                    val line = readLine(input) ?: break // clean close between jobs (or a probe)
                    val h = Json.decode(line)
                    val sid = h["s"] as? String ?: throw IOException("Bad header")
                    val count = (h["c"] as Number).toInt()
                    val total = (h["t"] as Number).toLong()
                    val isJoin = h.containsKey("j")
                    val length = if (isJoin) 0L else (h["l"] as Number).toLong()
                    if (length < 0) throw IOException("Bad range")

                    if (session == null) {
                        when (val r = attach(sid, count, total)) {
                            is Attach.Joined -> session = r.session
                            Attach.AlreadyComplete -> {
                                // A spare connection arriving after everything was received.
                                if (isJoin) { reply(out, "OK"); continue }
                                refuse(input, out, length, buffer, "transfer already finished"); break
                            }
                            Attach.Failed -> { refuse(input, out, length, buffer, "transfer aborted"); break }
                        }
                    }
                    val s = session!!
                    if (s.id != sid) throw IOException("Mixed sessions on one connection")
                    if (s.failed) { refuse(input, out, length, buffer, "transfer aborted"); break }
                    if (isJoin) { reply(out, "OK"); continue }

                    val index = (h["i"] as Number).toInt()
                    val name = h["n"] as? String ?: "received_file"
                    val size = (h["z"] as Number).toLong()
                    val offset = (h["o"] as Number).toLong()
                    if (offset < 0 || offset + length > size) throw IOException("Bad range")

                    val file = synchronized(s) {
                        // Checked under the same lock fail() uses, so a file can't be created
                        // after the session was aborted (it would never be cleaned up).
                        if (s.failed) throw IOException("Transfer aborted")
                        s.files.getOrPut(index) {
                            listener.onFileStarted(name, size)
                            FileState(name, size, openSink(name, size))
                        }
                    }

                    var pos = offset
                    var left = length
                    while (left > 0) {
                        if (!keepGoing() || s.failed) throw IOException("Transfer stopped")
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (n < 0) throw IOException("Connection closed mid-file")
                        file.sink.write(pos, buffer, 0, n)
                        pos += n
                        left -= n
                        file.received.addAndGet(n.toLong())
                        listener.onBytes(sid, n.toLong(), s.received.addAndGet(n.toLong()), s.total, file.name)
                    }

                    // Whoever writes the last byte of a file finalizes it. Decided under the
                    // session lock (the one fail() uses), so a file is either committed or
                    // aborted — never "saved" and then deleted by a concurrent failure.
                    val finished = synchronized(s) {
                        if (!s.failed && !file.done && file.received.get() >= file.size) { file.done = true; true } else false
                    }
                    if (finished) {
                        file.sink.commit()
                        s.completedFiles.incrementAndGet()
                        listener.onFileSaved(file.sink.displayName)
                    } else if (s.failed) {
                        throw IOException("Transfer aborted")
                    }
                    reply(out, "OK")
                }
            } catch (e: Exception) {
                session?.let { fail(it, e.message ?: "error") }
                if (keepGoing()) listener.onError(e.message ?: "Transfer error")
            } finally {
                try { socket.close() } catch (_: Exception) { }
                session?.let { s ->
                    if (s.activeConnections.decrementAndGet() == 0) checkAbandoned(s)
                }
            }
        }

        private sealed class Attach {
            class Joined(val session: Session) : Attach()
            object AlreadyComplete : Attach()
            object Failed : Attach()
        }

        private fun attach(sid: String, count: Int, total: Long): Attach = synchronized(sessions) {
            when (sid) {
                in failedIds -> Attach.Failed
                in completedIds -> Attach.AlreadyComplete
                else -> Attach.Joined(
                    sessions.getOrPut(sid) { Session(sid, count, total) }.also { it.activeConnections.incrementAndGet() }
                )
            }
        }

        /**
         * Refuse a job: read and discard its body first, so the sender is still listening
         * when the "ERR" arrives (closing with unread data would reset the connection and
         * the sender would only see "connection reset" instead of the reason).
         */
        private fun refuse(input: InputStream, out: OutputStream, length: Long, buffer: ByteArray, reason: String) {
            var left = length
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) return
                left -= n
            }
            reply(out, "ERR $reason")
        }

        private fun reply(out: OutputStream, msg: String) {
            out.write((msg + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }

        private fun fail(s: Session, reason: String) {
            val toAbort = synchronized(s) {
                if (s.failed) return
                s.failed = true
                s.files.values.filter { !it.done }
            }
            toAbort.forEach { try { it.sink.abort() } catch (_: Exception) { } }
            synchronized(sessions) {
                sessions.remove(s.id)
                failedIds.add(s.id)
                while (failedIds.size > 100) failedIds.remove(failedIds.first())
            }
        }

        /**
         * All connections of a session closed. If it's complete, forget it. If not, wait a
         * moment (another worker may still be connecting) and then discard partial files.
         */
        private fun checkAbandoned(s: Session) {
            if (s.isComplete && !s.failed) {
                synchronized(sessions) {
                    sessions.remove(s.id)
                    completedIds.add(s.id)
                    while (completedIds.size > 100) completedIds.remove(completedIds.first())
                }
                return
            }
            if (s.failed) return
            // Every connection joins before taking work, so reaching zero connections with
            // files missing means the sender is gone. Short grace, then discard partial files.
            Thread {
                try { Thread.sleep(ABANDON_GRACE_MS) } catch (_: InterruptedException) { }
                if (s.activeConnections.get() == 0 && !s.isComplete) fail(s, "sender went away")
            }.apply { isDaemon = true }.start()
        }

        /** Abort everything in progress (receive mode turned off). */
        fun abortAll() {
            val all = synchronized(sessions) { sessions.values.toList() }
            all.forEach { fail(it, "stopped") }
        }
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    /** Reads one '\n'-terminated UTF-8 line. Returns null on EOF before any byte. */
    private fun readLine(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (bytes.size() == 0) return null
                throw IOException("Connection closed mid-header")
            }
            if (b == '\n'.code) return bytes.toString("UTF-8").trimEnd('\r')
            bytes.write(b)
            if (bytes.size() > MAX_HEADER) throw IOException("Header too long")
        }
    }

    /** Minimal JSON for flat objects of strings and numbers (org.json isn't available in JVM tests). */
    object Json {
        fun encode(map: Map<String, Any>): String = buildString {
            append('{')
            map.entries.forEachIndexed { i, (k, v) ->
                if (i > 0) append(',')
                appendString(k); append(':')
                when (v) {
                    is Number -> append(v.toLong())
                    else -> appendString(v.toString())
                }
            }
            append('}')
        }

        private fun StringBuilder.appendString(s: String) {
            append('"')
            for (c in s) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
            append('"')
        }

        fun decode(text: String): Map<String, Any> {
            val result = HashMap<String, Any>()
            var i = 0
            fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
            fun expect(c: Char) { ws(); if (i >= text.length || text[i] != c) throw IOException("Bad JSON"); i++ }
            fun str(): String {
                expect('"')
                val sb = StringBuilder()
                while (true) {
                    if (i >= text.length) throw IOException("Bad JSON")
                    val c = text[i++]
                    when (c) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            when (val e = text[i++]) {
                                'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                                'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                                'u' -> { sb.append(text.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                                else -> sb.append(e) // \" \\ \/
                            }
                        }
                        else -> sb.append(c)
                    }
                }
            }
            fun value(): Any {
                ws()
                if (text[i] == '"') return str()
                val start = i
                while (i < text.length && (text[i].isDigit() || text[i] in "-+.eE")) i++
                val num = text.substring(start, i)
                return num.toLongOrNull() ?: num.toDouble()
            }
            expect('{')
            ws()
            if (text[i] == '}') return result
            while (true) {
                val k = str()
                expect(':')
                result[k] = value()
                ws()
                when (text[i++]) {
                    ',' -> continue
                    '}' -> return result
                    else -> throw IOException("Bad JSON")
                }
            }
        }
    }
}
