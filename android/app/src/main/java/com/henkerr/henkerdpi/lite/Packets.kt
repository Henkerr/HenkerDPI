package com.henkerr.henkerdpi.lite

/** IPv4, TCP and UDP headers: just enough to read what apps send and answer them. */
object Packets {
    const val TCP = 6
    const val UDP = 17

    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10

    fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff
    fun u16(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)
    fun i32(b: ByteArray, o: Int) = (u16(b, o) shl 16) or u16(b, o + 2)
    fun p16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte()
    }
    fun p32(b: ByteArray, o: Int, v: Int) {
        p16(b, o, v ushr 16); p16(b, o + 2, v)
    }

    fun ip(s: String): Int = s.split(".").fold(0) { a, p -> (a shl 8) or p.toInt() }
    fun ipBytes(v: Int) = ByteArray(4).also { p32(it, 0, v) }
    fun ipText(v: Int) = ipBytes(v).joinToString(".") { (it.toInt() and 255).toString() }

    private fun sum(b: ByteArray, from: Int, to: Int, start: Long = 0): Long {
        var s = start
        var i = from
        while (i + 1 < to) { s += u16(b, i); i += 2 }
        if (i < to) s += (u8(b, i) shl 8)
        return s
    }

    private fun fold(sum: Long): Int {
        var s = sum
        while (s ushr 16 != 0L) s = (s and 0xffff) + (s ushr 16)
        return s.toInt().inv() and 0xffff
    }

    fun checksum(b: ByteArray, from: Int, to: Int) = fold(sum(b, from, to))

    /** Checksum of a TCP/UDP segment at [from], including the IPv4 pseudo header. */
    fun l4Checksum(b: ByteArray, from: Int, to: Int, proto: Int): Int =
        fold(sum(b, from, to, sum(b, 12, 20) + proto + (to - from)))

    private fun ipHeader(b: ByteArray, proto: Int, src: Int, dst: Int) {
        b[0] = 0x45
        p16(b, 2, b.size)
        p16(b, 6, 0x4000)                 // don't fragment
        b[8] = 64
        b[9] = proto.toByte()
        p32(b, 12, src); p32(b, 16, dst)
        p16(b, 10, checksum(b, 0, 20))
    }

    fun tcp(
        src: Int, sport: Int, dst: Int, dport: Int, seq: Int, ack: Int, flags: Int, window: Int,
        options: ByteArray? = null, payload: Int = 0, fill: ((ByteArray, Int) -> Unit)? = null,
    ): ByteArray {
        val head = 20 + (options?.size ?: 0)
        val b = ByteArray(20 + head + payload)
        ipHeader(b, TCP, src, dst)
        p16(b, 20, sport); p16(b, 22, dport)
        p32(b, 24, seq); p32(b, 28, ack)
        b[32] = ((head / 4) shl 4).toByte()
        b[33] = flags.toByte()
        p16(b, 34, window)
        options?.copyInto(b, 40)
        fill?.invoke(b, 20 + head)
        p16(b, 36, l4Checksum(b, 20, b.size, TCP))
        return b
    }

    fun udp(src: Int, sport: Int, dst: Int, dport: Int, data: ByteArray, len: Int = data.size): ByteArray {
        val b = ByteArray(28 + len)
        ipHeader(b, UDP, src, dst)
        p16(b, 20, sport); p16(b, 22, dport)
        p16(b, 24, 8 + len)
        data.copyInto(b, 28, 0, len)
        val c = l4Checksum(b, 20, b.size, UDP)
        p16(b, 26, if (c == 0) 0xffff else c)
        return b
    }

    /** ICMP "port unreachable" for [original], as the host it was sent to would answer. */
    fun unreachable(original: ByteArray): ByteArray {
        val quoted = minOf(original.size, (u8(original, 0) and 15) * 4 + 8)
        val b = ByteArray(28 + quoted)
        ipHeader(b, 1, i32(original, 16), i32(original, 12))
        b[20] = 3; b[21] = 3
        original.copyInto(b, 28, 0, quoted)
        p16(b, 22, checksum(b, 20, b.size))
        return b
    }
}
