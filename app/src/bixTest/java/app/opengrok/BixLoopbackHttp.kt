package app.opengrok

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Test-only loopback HTTP/1.1 fixture, usable with the Android compile bootclasspath. */
internal class BixLoopbackHttp(private val handler: (Request) -> Reply) : Closeable {
    data class Request(val method: String, val target: String, val headers: Map<String,String>, val body: String)
    data class Reply(val status: Int, val body: String)
    private val listener = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool()
    private val active = ConcurrentHashMap.newKeySet<Socket>()
    val port = listener.localPort

    init {
        workers.execute {
            while (!listener.isClosed) {
                val peer = try { listener.accept() } catch (_: IOException) { break }
                active.add(peer)
                workers.execute {
                    try { peer.use { it.soTimeout = 30_000; serve(it) } }
                    catch (_: IOException) { /* deliberate EOF in a test or teardown */ }
                    finally { active.remove(peer) }
                }
            }
        }
    }

    private fun line(input: BufferedInputStream): String {
        val out = StringBuilder()
        repeat(8192) {
            val n = input.read()
            if (n < 0) throw IOException("fixture EOF")
            if (n == 10) return out.toString().trimEnd('\r')
            out.append(n.toChar())
        }
        throw IOException("fixture header too long")
    }

    private fun serve(socket: Socket) {
        val u = socket.getInputStream().buffered()
        val first = line(u).split(" ")
        if (first.size < 3) throw IOException("fixture header invalid")
        val fields = LinkedHashMap<String,String>()
        repeat(50) {
            val h = line(u)
            if (h.isEmpty()) return respond(socket, first, fields, u)
            fields[h.substringBefore(':').trim().lowercase(Locale.US)] = h.substringAfter(':').trim()
        }
        throw IOException("fixture headers too many")
    }

    private fun respond(socket: Socket, first: List<String>, fields: Map<String,String>, u: BufferedInputStream) {
        val bytes = ByteArray((fields["content-length"]?.toIntOrNull() ?: 0).also { require(it in 0..4*1024*1024) })
        var at = 0
        while (at < bytes.size) {
            val n = u.read(bytes, at, bytes.size-at)
            if (n < 0) throw IOException("fixture request body closed")
            at += n
        }
        val r = handler(Request(first[0], first[1], fields, bytes.toString(Charsets.UTF_8)))
        val body = r.body.toByteArray()
        val out = socket.getOutputStream()
        out.write(("HTTP/1.1 ${r.status} Fixture\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    override fun close() {
        listener.close()
        active.forEach { runCatching { it.close() } }
        workers.shutdownNow()
    }
}
