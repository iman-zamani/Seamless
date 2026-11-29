package com.example.seamless

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Collections
import kotlin.random.Random

class FastProtocolTest {
    private lateinit var outDir: File
    private lateinit var server: ServerSocket
    private val saved = Collections.synchronizedList(ArrayList<String>())
    private val errors = Collections.synchronizedList(ArrayList<String>())

    /** Minimal receiver like the app's, but writing to a temp folder. */
    private fun startReceiver(): FastProtocol.Receiver {
        val receiver = FastProtocol.Receiver(
            openSink = { name, _ ->
                val file = File(outDir, name)
                val raf = RandomAccessFile(file, "rw")
                object : FastProtocol.Sink {
                    override val displayName = name
                    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                        val bb = ByteBuffer.wrap(buffer, offset, length)
                        var pos = position
                        while (bb.hasRemaining()) pos += raf.channel.write(bb, pos)
                    }
                    override fun commit() = raf.close()
                    override fun abort() { raf.close(); file.delete() }
                }
            },
            listener = object : FastProtocol.Listener {
                override fun onFileSaved(displayName: String) { saved.add(displayName) }
                override fun onError(message: String) { errors.add(message) }
            },
        )
        server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(FastProtocol.PORT)) }
        Thread {
            try {
                while (true) {
                    val c = server.accept()
                    Thread { receiver.handleConnection(c) }.start()
                }
            } catch (_: Exception) { }
        }.start()
        return receiver
    }

    @Before fun setUp() { outDir = Files.createTempDirectory("seamless-test").toFile() }

    @After fun tearDown() { if (::server.isInitialized) server.close(); outDir.deleteRecursively() }

    private fun makeFile(name: String, size: Int): File {
        val dir = File(outDir.parentFile, "src-" + outDir.name).apply { mkdirs() }
        return File(dir, name).apply { writeBytes(Random(size).nextBytes(size)) }
    }

    private fun send(files: List<File>, onBytes: (Int, Long) -> Unit = { _, _ -> }): FastProtocol.Sender =
        FastProtocol.Sender(
            host = "127.0.0.1",
            files = files.map { FastProtocol.FileInfo(it.name, it.length()) },
            openAt = { i, off -> FileInputStream(files[i]).also { it.channel.position(off) } },
            onBytes = onBytes,
        )

    @Test fun plansChunksForBigFilesOnly() {
        val jobs = FastProtocol.planJobs(
            listOf(FastProtocol.FileInfo("a", 10), FastProtocol.FileInfo("b", 0), FastProtocol.FileInfo("c", 40L shl 20))
        )
        assertEquals(listOf(0, 1, 2, 2, 2), jobs.map { it.fileIndex })
        assertEquals(40L shl 20, jobs.filter { it.fileIndex == 2 }.sumOf { it.length })
    }

    @Test fun jsonRoundTripsUnicodeAndEscapes() {
        val name = "فیلم \"final\" \\ cut 🎬\n.mp4"
        val decoded = FastProtocol.Json.decode(FastProtocol.Json.encode(mapOf("n" to name, "z" to 123456789012L)))
        assertEquals(name, decoded["n"])
        assertEquals(123456789012L, decoded["z"])
        // Python's json.dumps escapes non-ASCII as \\uXXXX (surrogate pairs for emoji)
        assertEquals("فی🎬", FastProtocol.Json.decode("{\"n\":\"\\u0641\\u06cc\\ud83c\\udfac\"}")["n"])
    }

    @Test fun transfersFilesInParallelAndIntact() {
        startReceiver()
        val files = listOf(
            makeFile("empty.txt", 0),
            makeFile("small.bin", 1234),
            makeFile("فیلم.mkv", 70 * 1024 * 1024 + 7), // split into 5 chunks across 4 streams
            makeFile("photo.jpg", 3 * 1024 * 1024),
        )
        var reported = 0L
        send(files) { _, n -> synchronized(this) { reported += n } }.run()

        assertEquals(files.sumOf { it.length() }, reported)
        assertEquals(files.map { it.name }.toSet(), saved.toSet())
        for (f in files) assertArrayEquals(f.name, f.readBytes(), File(outDir, f.name).readBytes())
        assertTrue(errors.isEmpty())
    }

    @Test fun cancelledTransferLeavesNoPartialFiles() {
        startReceiver()
        val big = makeFile("big.bin", 200 * 1024 * 1024)
        var sent = 0L
        lateinit var sender: FastProtocol.Sender
        sender = send(listOf(big)) { _, n ->
            val total = synchronized(this) { sent += n; sent }
            if (total > (20L shl 20)) sender.cancel() // cancel after ~20 MB
        }
        var thrown: Exception? = null
        try { sender.run() } catch (e: Exception) { thrown = e }
        assertTrue("run() should report cancellation", thrown is FastProtocol.CancelledException)
        Thread.sleep(6500) // receiver discards abandoned sessions after a 5 s grace
        assertTrue("partial file should be removed", !File(outDir, "big.bin").exists())
        assertTrue(saved.isEmpty())
    }

    @Test fun lateChunkForFailedSessionIsRefused() {
        startReceiver()
        fun header(off: Long, len: Long) = FastProtocol.Json.encode(linkedMapOf(
            "v" to 2, "s" to "deadbeefdeadbeef", "i" to 0, "c" to 1, "t" to (32L shl 20),
            "n" to "late.bin", "z" to (32L shl 20), "o" to off, "l" to len)) + "\n"
        // First connection dies mid-chunk -> session fails, partial file removed.
        java.net.Socket("127.0.0.1", FastProtocol.PORT).use { s ->
            s.getOutputStream().write(header(0, 16L shl 20).toByteArray())
            s.getOutputStream().write(ByteArray(1 shl 20))
        }
        Thread.sleep(300)
        // A late connection for the same session must get ERR, not a fresh "OK".
        java.net.Socket("127.0.0.1", FastProtocol.PORT).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write(header(16L shl 20, 16L shl 20).toByteArray())
            s.getOutputStream().write(ByteArray(16 shl 20)) // body is drained, then ERR is sent
            val reply = s.getInputStream().bufferedReader().readLine()
            assertTrue("expected ERR, got $reply", reply.startsWith("ERR"))
        }
        assertTrue(!File(outDir, "late.bin").exists())
        assertTrue(saved.isEmpty())
    }

    @Test fun unsplittableSourcesAreSentAsOneJob() {
        val jobs = FastProtocol.planJobs(listOf(FastProtocol.FileInfo("pipe", 100L shl 20, splittable = false)))
        assertEquals(1, jobs.size)
        assertEquals(100L shl 20, jobs[0].length)
    }

    @Test fun slowFileOpenDoesNotAbortTheTransfer() {
        startReceiver()
        val files = (1..5).map { makeFile("photo$it.jpg", 100_000 + it) }
        val sender = FastProtocol.Sender(
            "127.0.0.1", files.map { FastProtocol.FileInfo(it.name, it.length()) },
            openAt = { i, off ->
                if (i == 3) Thread.sleep(8000) // e.g. a cloud file that takes long to open
                FileInputStream(files[i]).also { it.channel.position(off) }
            },
            onBytes = { _, _ -> },
        )
        sender.run()
        Thread.sleep(500)
        assertEquals(files.map { it.name }.toSet(), saved.toSet())
        for (f in files) assertArrayEquals(f.readBytes(), File(outDir, f.name).readBytes())
    }
}
