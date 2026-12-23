package com.henkerr.henkerdpi.lite

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

/**
 * Finds the technique this line needs, like macos/autotune_mac.py: one that opens
 * a blocked site without breaking sites that were never blocked.
 */
class Tuner(private val dns: Dns, private val cancelled: () -> Boolean) {

    /** The technique, and whether the result is worth remembering for this network. */
    fun choose(): Pair<String, Boolean> {
        val deadline = System.nanoTime() + BUDGET_NS
        fun late() = cancelled() || System.nanoTime() > deadline
        val default = Desync.TECHNIQUES.first()

        if (CONTROLS.none { handshake(it, "none") }) return default to false      // offline
        val target = PROBES.firstOrNull { !late() && !works(it, "none") }
        for (technique in Desync.TECHNIQUES) {
            if (late()) break
            if (target != null && !works(target, technique)) continue
            if (CONTROLS.all { works(it, technique) }) return technique to true
        }
        return default to false
    }

    // One reset can be coincidence, two in a row are the line.
    private fun works(host: String, technique: String) =
        handshake(host, technique) || handshake(host, technique)

    /** A full, certificate-checked handshake: a block page cannot pass for the site. */
    private fun handshake(host: String, technique: String): Boolean {
        try {
            val address = dns.resolve(host).first()
            Socket().use { s ->
                s.connect(InetSocketAddress(address, 443), TIMEOUT_MS)
                s.soTimeout = TIMEOUT_MS
                s.tcpNoDelay = true
                val tls = SSLContext.getDefault().createSSLEngine(host, 443).apply {
                    useClientMode = true
                    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                }
                val end = System.nanoTime() + TIMEOUT_MS * 1_000_000L
                val out = ByteBuffer.allocate(tls.session.packetBufferSize)
                var inp = ByteBuffer.allocate(tls.session.packetBufferSize * 2)
                val app = ByteBuffer.allocate(tls.session.applicationBufferSize * 2)
                val none = ByteBuffer.allocate(0)
                val chunk = ByteArray(16 * 1024)
                var first = true
                var done = false
                tls.beginHandshake()
                while (!done && System.nanoTime() < end) when (tls.handshakeStatus) {
                    HandshakeStatus.NEED_WRAP -> {
                        out.clear()
                        val r = tls.wrap(none, out)
                        val bytes = out.array().copyOf(out.position())
                        if (first) send(s, Desync.plan(bytes, technique)) else s.getOutputStream().write(bytes)
                        first = false
                        done = r.handshakeStatus == HandshakeStatus.FINISHED
                    }
                    HandshakeStatus.NEED_TASK -> tls.delegatedTask?.run()
                    HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> done = true
                    else -> {
                        inp.flip()
                        val r = tls.unwrap(inp, app)
                        inp.compact()
                        done = r.handshakeStatus == HandshakeStatus.FINISHED
                        if (r.status == Status.CLOSED) return false
                        if (r.status == Status.BUFFER_UNDERFLOW) {
                            val n = s.getInputStream().read(chunk)
                            if (n < 0) return false
                            if (inp.remaining() < n)
                                inp = ByteBuffer.allocate(inp.capacity() * 2 + n).also { b -> inp.flip(); b.put(inp) }
                            inp.put(chunk, 0, n)
                        }
                    }
                }
                return done
            }
        } catch (_: Exception) {
            return false
        }
    }

    private fun send(s: Socket, chunks: List<Desync.Chunk>) {
        for (c in chunks) {
            if (c.delay > 0) Thread.sleep(c.delay)
            if (c.ttl > 0) ttl(s, c.ttl)
            if (c.urgent) s.sendUrgent(ByteBuffer.wrap(c.data)) else s.getOutputStream().write(c.data)
            if (c.ttl > 0) ttl(s, 64)
        }
    }

    private fun ttl(s: Socket, value: Int) = ParcelFileDescriptor.fromSocket(s).use {
        Os.setsockoptInt(it.fileDescriptor, OsConstants.IPPROTO_IP, OsConstants.IP_TTL, value)
    }

    companion object {
        val PROBES = listOf("discord.com", "gateway.discord.gg", "x.com", "www.instagram.com")
        val CONTROLS = listOf("www.google.com", "www.cloudflare.com")
        private const val TIMEOUT_MS = 5000
        private const val BUDGET_NS = 90_000_000_000L
    }
}
