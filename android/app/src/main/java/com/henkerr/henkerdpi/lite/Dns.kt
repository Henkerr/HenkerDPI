package com.henkerr.henkerdpi.lite

import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLConnection
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Answers DNS over HTTPS or TLS; [systemServers] are the network's own, for local names.
 * [connect] and [socket] open the connection on the current network: a kept-alive one
 * from the network before it would only time out.
 */
class Dns(
    private val systemServers: () -> List<InetAddress>,
    private val connect: (URL) -> URLConnection = URL::openConnection,
    private val socket: () -> Socket = ::Socket,
) {
    private class Cached(val answer: ByteArray, val records: List<Int>, val at: Long, val ttl: Int)

    private val cache = HashMap<Pair<String, Int>, Cached>()

    /** The chosen one goes first; the others still step in when it does not answer. */
    @Volatile internal var order = Options.RESOLVERS; private set

    fun prefer(server: String?) {
        val new = Options.RESOLVERS.sortedBy { it != server }
        if (new != order) { order = new; forget() }
    }

    /** Raw DNS query in, raw answer out. Null when nothing could answer. */
    fun answer(query: ByteArray): ByteArray? {
        val (name, type) = question(query) ?: return null
        // The tunnel is IPv4 only, and an HTTPS record would advertise the QUIC
        // that the engine refuses. "No such record" makes apps use A at once.
        if (type == AAAA || type == HTTPS) return empty(query)
        if (isLocal(name)) return system(query)
        // Every request saved is a radio that stays asleep and a page that opens sooner.
        cached(query, name to type)?.let { return it }
        return encrypted(query)?.also { store(it, name to type) } ?: system(query)
    }

    /** Answers can differ between networks, so a new one starts empty. */
    fun forget() = synchronized(cache) { cache.clear() }

    internal fun store(answer: ByteArray, key: Pair<String, Int>, now: Long = System.currentTimeMillis()) {
        if (question(answer) != key) return                    // about another name: never file it under this one
        val records = records(answer)
        val ttl = records.minOfOrNull { Packets.i32(answer, it + 4) } ?: return
        if (ttl <= 0 || records.size != Packets.u16(answer, 6) || answer[3].toInt() and 15 != 0) return
        synchronized(cache) {
            if (cache.size >= 512) cache.clear()
            cache[key] = Cached(answer.copyOf(), records, now, ttl)
        }
    }

    /** The stored answer as the resolver would give it now: same question, less time to live. */
    internal fun cached(query: ByteArray, key: Pair<String, Int>, now: Long = System.currentTimeMillis()): ByteArray? {
        val c = synchronized(cache) { cache[key] } ?: return null
        val age = (now - c.at) / 1000
        if (age !in 0 until c.ttl) return null
        val r = c.answer.copyOf()
        query.copyInto(r, 0, 0, 2)
        query.copyInto(r, 12, 12, afterQuestion(query))        // some clients vary the case and check it
        for (o in c.records) Packets.p32(r, o + 4, Packets.i32(r, o + 4) - age.toInt())
        return r
    }

    fun resolve(host: String): List<InetAddress> = answer(query(host))?.let(::addresses) ?: emptyList()

    private fun encrypted(query: ByteArray): ByteArray? {
        for (server in order) try {
            val body = if (server == QUAD9) overTls(server, query) else overHttps(server, query)
            if (body != null && body.size >= 12) {
                query.copyInto(body, 0, 0, 2)
                return body
            }
        } catch (_: Exception) {
            // this resolver is blocked or down: ask the next one
        }
        return null
    }

    private fun overHttps(server: String, query: ByteArray): ByteArray? {
        val c = connect(URL("https://$server/dns-query")) as HttpsURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3500
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/dns-message")
        c.setRequestProperty("Accept", "application/dns-message")
        c.outputStream.use { it.write(query) }
        if (c.responseCode == 200) return c.inputStream.use { it.readBytes() }
        c.errorStream?.close()
        return null
    }

    /** Quad9 answers HTTP/1.1, all that HttpsURLConnection speaks, with "505". This it does take. */
    private fun overTls(server: String, query: ByteArray): ByteArray = socket().use { plain ->
        plain.connect(InetSocketAddress(server, 853), 2500)
        plain.soTimeout = 3500
        ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, server, 853, true) as SSLSocket).use { s ->
            // Without this any valid certificate would do, not only the one for this address.
            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            s.outputStream.write(byteArrayOf((query.size shr 8).toByte(), query.size.toByte()) + query)
            val answer = DataInputStream(s.inputStream)
            ByteArray(answer.readUnsignedShort()).also(answer::readFully)
        }
    }

    private fun system(query: ByteArray): ByteArray? {
        for (server in systemServers()) try {
            DatagramSocket().use { s ->
                s.soTimeout = 2500
                s.connect(server, 53)
                s.send(DatagramPacket(query, query.size))
                val p = DatagramPacket(ByteArray(4096), 4096)
                s.receive(p)
                if (p.length >= 12) return p.data.copyOf(p.length)
            }
        } catch (_: Exception) {
        }
        return null
    }

    companion object {
        private const val A = 1
        private const val AAAA = 28
        private const val HTTPS = 65
        private const val QUAD9 = "9.9.9.9"

        fun isLocal(name: String) = '.' !in name ||
            listOf(".local", ".lan", ".home", ".internal", ".home.arpa").any(name::endsWith)

        fun query(host: String): ByteArray {
            val head = byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0)
            val labels = host.split(".").fold(ByteArray(0)) { a, l -> a + l.length.toByte() + l.toByteArray(Charsets.US_ASCII) }
            return head + labels + byteArrayOf(0, 0, A.toByte(), 0, 1)
        }

        /** (lower-case name, type) of the first question. */
        fun question(q: ByteArray): Pair<String, Int>? = try {
            var o = 12
            val name = StringBuilder()
            while (q[o].toInt() != 0) {
                val n = Packets.u8(q, o)
                if (name.isNotEmpty()) name.append('.')
                name.append(String(q, o + 1, n, Charsets.US_ASCII))
                o += n + 1
            }
            Packets.u16(q, o + 3)                              // a query cut short of its class is no query
            name.toString().lowercase() to Packets.u16(q, o + 1)
        } catch (e: IndexOutOfBoundsException) {
            null
        }

        private fun afterQuestion(q: ByteArray): Int {
            var o = 12
            while (q[o].toInt() != 0) o += Packets.u8(q, o) + 1
            return o + 5
        }

        fun empty(q: ByteArray): ByteArray {
            val r = q.copyOf(afterQuestion(q))
            Packets.p16(r, 2, 0x8180)
            Packets.p16(r, 4, 1)
            for (o in 6..10 step 2) Packets.p16(r, o, 0)
            return r
        }

        /** Where the fixed part (type, class, TTL, length) of each answer record starts. */
        private fun records(r: ByteArray): List<Int> {
            val out = ArrayList<Int>()
            try {
                var o = afterQuestion(r)
                repeat(Packets.u16(r, 6)) {
                    while (r[o].toInt() != 0 && Packets.u8(r, o) < 0xc0) o += Packets.u8(r, o) + 1
                    o += if (r[o].toInt() == 0) 1 else 2
                    val next = o + 10 + Packets.u16(r, o + 8)
                    if (next > r.size) return out
                    out += o
                    o = next
                }
            } catch (_: IndexOutOfBoundsException) {
            }
            return out
        }

        fun addresses(r: ByteArray): List<InetAddress> =
            records(r).filter { Packets.u16(r, it) == A && Packets.u16(r, it + 8) == 4 }
                .map { InetAddress.getByAddress(r.copyOfRange(it + 10, it + 14)) }
    }
}
