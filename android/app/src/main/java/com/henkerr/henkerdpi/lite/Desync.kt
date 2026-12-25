package com.henkerr.henkerdpi.lite

/**
 * Reshapes a connection's first bytes so a DPI cannot read the host name.
 *
 * A port of macos/desync.py; the reasoning behind each technique is there. Like
 * the Mac, an app without root cannot inject a decoy into a TCP stream, only decide
 * how the real bytes are framed. "oob" is the phones' own: a junk byte marked urgent
 * follows the first one. The server's TCP takes it out of the stream; a DPI that
 * ignores the urgent flag no longer sees TLS. Inside the host name it is not enough:
 * a DPI tested reset such a connection before the rest was even sent.
 */
object Desync {
    val TECHNIQUES = listOf("tlsrec", "tlsrec+split", "split:sni", "split:record", "disorder", "oob", "none")
    const val SEGMENT_DELAY_MS = 20L
    const val DISORDER_TTL = 3

    /** Bytes to write in one go. [delay] is the wait before them; [ttl] 0 means normal. [urgent] adds the junk byte. */
    class Chunk(val data: ByteArray, val delay: Long = 0, val ttl: Int = 0, val urgent: Boolean = false)

    /** Length of the leading TLS handshake record; 0 when more bytes are needed, -1 if not TLS. */
    fun recordLength(b: ByteArray, len: Int = b.size): Int {
        if (len == 0) return 0
        if (b[0].toInt() != 0x16) return -1
        return if (len < 5) 0 else 5 + Packets.u16(b, 3)
    }

    fun sni(b: ByteArray): String? = try {
        if (b[0].toInt() != 0x16 || b[5].toInt() != 1) null
        else {
            var o = 5 + 4 + 2 + 32
            o += 1 + Packets.u8(b, o)
            o += 2 + Packets.u16(b, o)
            o += 1 + Packets.u8(b, o)
            val end = o + 2 + Packets.u16(b, o)
            o += 2
            var host: String? = null
            while (o + 4 <= end && host == null) {
                val len = Packets.u16(b, o + 2)
                if (Packets.u16(b, o) == 0) host = String(b, o + 9, Packets.u16(b, o + 7), Charsets.US_ASCII)
                o += 4 + len
            }
            host
        }
    } catch (e: IndexOutOfBoundsException) {
        null
    }

    fun reframe(b: ByteArray, cut: Int): ByteArray? {
        val end = recordLength(b)
        if (end < 5 || end > b.size || cut <= 0 || cut >= end - 5) return null
        val out = ByteArray(b.size + 5)
        b.copyInto(out, 0, 0, 5 + cut)
        Packets.p16(out, 3, cut)
        b.copyInto(out, 5 + cut, 0, 3)
        Packets.p16(out, 5 + cut + 3, end - 5 - cut)
        b.copyInto(out, 10 + cut, 5 + cut)
        return out
    }

    private fun find(b: ByteArray, what: ByteArray): Int =
        (0..b.size - what.size).firstOrNull { i -> what.indices.all { b[i + it] == what[it] } } ?: -1

    private fun sniCut(b: ByteArray): Int {
        val host = sni(b)
        if (!host.isNullOrEmpty()) {
            val at = find(b, host.toByteArray(Charsets.US_ASCII))
            if (at != -1) return maxOf(1, at + host.length / 2 - 5)
        }
        return maxOf(1, (b.size - 5) / 3)
    }

    private fun hostHeaderCut(b: ByteArray): Int {
        val text = String(b, Charsets.ISO_8859_1).lowercase()
        val at = text.indexOf("\r\nhost:")
        if (at == -1) return 0
        val end = text.indexOf("\r\n", at + 7)
        return if (end == -1) 0 else at + 7 + maxOf(1, (end - at - 7) / 2)
    }

    private fun split(b: ByteArray, cut: Int, ttl: Int = 0, urgent: Boolean = false): List<Chunk> =
        if (cut <= 0 || cut >= b.size) listOf(Chunk(b))
        else listOf(
            Chunk(b.copyOfRange(0, cut), ttl = ttl, urgent = urgent),
            Chunk(b.copyOfRange(cut, b.size), delay = SEGMENT_DELAY_MS),
        )

    fun plan(first: ByteArray, technique: String): List<Chunk> {
        if (technique == "none" || first.isEmpty()) return listOf(Chunk(first))
        if (first[0].toInt() != 0x16)
            return if ("split" in technique) split(first, hostHeaderCut(first)) else listOf(Chunk(first))
        val cut = sniCut(first)
        return when (technique) {
            "tlsrec" -> listOf(Chunk(reframe(first, cut) ?: first))
            "tlsrec+split" -> reframe(first, cut)?.let { split(it, 1) } ?: listOf(Chunk(first))
            "split:sni" -> split(first, cut + 5)
            "split:record" -> split(first, 1)
            "disorder" -> split(first, cut + 5, DISORDER_TTL)
            "oob" -> split(first, 1, urgent = true)
            else -> listOf(Chunk(first))
        }
    }

    /**
     * Whether a datagram opens a voice or video call: Discord's IP discovery or a STUN
     * binding request. A DPI judges a UDP flow by its first packets, so a few junk ones
     * go ahead of these. Unlike in TCP they are harmless if they arrive: the server
     * drops what it does not know.
     */
    fun opensCall(b: ByteArray, at: Int, len: Int): Boolean =
        (len == 74 && Packets.u16(b, at) == 1 && Packets.u16(b, at + 2) == 70) ||
            (len >= 20 && Packets.u16(b, at) == 1 && Packets.i32(b, at + 4) == STUN_COOKIE)

    private const val STUN_COOKIE = 0x2112A442
    const val DECOY_SIZE = 64
    const val DECOYS = 6
    const val DECOY_ROUNDS = 3          // a call's opening packet is repeated when it gets lost
}
