package com.henkerr.henkerdpi.lite

import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private fun hello(host: String): ByteArray {
        fun p16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        val h = host.toByteArray()
        val ext = p16(0) + p16(h.size + 5) + p16(h.size + 3) + 0 + p16(h.size) + h
        val body = byteArrayOf(3, 3) + ByteArray(32) + 0 + p16(2) + byteArrayOf(0x13, 1) + byteArrayOf(1, 0) + p16(ext.size) + ext
        val hs = byteArrayOf(1, 0) + p16(body.size) + body
        return byteArrayOf(0x16, 3, 1) + p16(hs.size) + hs
    }

    /** Joins the TLS records in [b] and returns the handshake bytes. */
    private fun payload(b: ByteArray): ByteArray {
        var out = ByteArray(0); var o = 0
        while (o < b.size) {
            assertEquals(0x16, b[o].toInt())
            val n = Packets.u16(b, o + 3)
            out += b.copyOfRange(o + 5, o + 5 + n); o += 5 + n
        }
        assertEquals(b.size, o)
        return out
    }

    @Test fun sni() {
        assertEquals("gateway.discord.gg", Desync.sni(hello("gateway.discord.gg")))
        assertNull(Desync.sni("GET / HTTP/1.1\r\n".toByteArray()))
        val h = hello("discord.com")
        for (n in 0 until h.size) if (n > 5) assertNull(Desync.sni(h.copyOf(n)).takeIf { it == "discord.com" })
    }

    @Test fun reframeKeepsEveryByteAndHidesTheName() {
        val h = hello("discord.com")
        val out = Desync.plan(h, "tlsrec").single().data
        assertArrayEquals(payload(h), payload(out))
        assertFalse(String(out, Charsets.ISO_8859_1).contains("discord.com"))
    }

    @Test fun everyTechniqueSendsTheSameHandshake() {
        val h = hello("www.instagram.com")
        for (t in Desync.TECHNIQUES) {
            val sent = Desync.plan(h, t).fold(ByteArray(0)) { a, c -> a + c.data }
            assertArrayEquals(t, payload(h), payload(sent))
        }
        val http = "GET / HTTP/1.1\r\nHost: discord.com\r\n\r\n".toByteArray()
        for (t in Desync.TECHNIQUES)
            assertArrayEquals(t, http, Desync.plan(http, t).fold(ByteArray(0)) { a, c -> a + c.data })
    }

    @Test fun callsAreRecognised() {
        val discovery = byteArrayOf(0, 1, 0, 70) + ByteArray(70)
        val stun = byteArrayOf(0, 1, 0, 0, 0x21, 0x12, 0xa4.toByte(), 0x42) + ByteArray(12) { 7 }
        assertTrue(Desync.opensCall(discovery, 0, 74)); assertTrue(Desync.opensCall(byteArrayOf(9, 9) + stun, 2, 20))
        assertFalse(Desync.opensCall(discovery, 0, 73)); assertFalse(Desync.opensCall(ByteArray(74), 0, 74))
        assertEquals(listOf(true, false), Desync.plan(hello("discord.com"), "oob").map { it.urgent })
    }

    @Test fun routesCoverThePublicInternetOnly() {
        val routes = Routes.complement(Routes.LOCAL)
        fun routed(ip: String) = routes.count { Routes.contains(it, Packets.ip(ip)) }
        for (ip in listOf("1.1.1.1", "8.8.8.8", "162.159.135.232", "198.18.0.1", "172.15.0.1", "172.32.0.1", "223.255.255.255"))
            assertEquals(ip, 1, routed(ip))
        for (ip in listOf("192.168.1.1", "10.0.0.1", "172.16.0.1", "172.31.9.9", "127.0.0.1", "224.0.0.251", "255.255.255.255"))
            assertEquals(ip, 0, routed(ip))
        val covered = (routes + Routes.LOCAL).sumOf { 1L shl (32 - it.bits) }
        assertEquals(1L shl 32, covered)
    }

    @Test fun checksumsVerify() {
        val a = Packets.ip("198.18.0.2"); val b = Packets.ip("1.1.1.1")
        for (n in listOf(0, 1, 7, 1400)) {
            val data = ByteArray(n) { (it * 7).toByte() }
            val t = Packets.tcp(a, 40000, b, 443, -5, 9, Packets.ACK, 1000, payload = n) { p, o -> data.copyInto(p, o) }
            assertEquals(0, Packets.checksum(t, 0, 20)); assertEquals(0, Packets.l4Checksum(t, 20, t.size, Packets.TCP))
            val u = Packets.udp(a, 40000, b, 53, data)
            assertEquals(0, Packets.checksum(u, 0, 20)); assertEquals(0, Packets.l4Checksum(u, 20, u.size, Packets.UDP))
            assertEquals(0, Packets.checksum(Packets.unreachable(u), 20, Packets.unreachable(u).size))
        }
    }

    @Test fun dns() {
        val q = Dns.query("discord.com").also { it[1] = 42 }
        assertEquals("discord.com" to 1, Dns.question(q))
        val e = Dns.empty(q)
        assertEquals(42, e[1].toInt()); assertEquals(0, Packets.u16(e, 6)); assertEquals(q.size, e.size)
        val answer = Dns.empty(q).also { Packets.p16(it, 6, 1) } +
            byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 162.toByte(), 159.toByte(), 1, 2)
        assertEquals("162.159.1.2", Dns.addresses(answer).single().hostAddress)
        assertTrue(Dns.isLocal("router")); assertTrue(Dns.isLocal("nas.local")); assertFalse(Dns.isLocal("x.com"))
    }

    /** Any app on the phone can send these, so none may throw: that would end the tunnel. */
    @Test fun hostileInputNeverThrows() {
        val dns = Dns({ emptyList() }); val rnd = kotlin.random.Random(1)
        val answer = Dns.empty(Dns.query("discord.com")).also { Packets.p16(it, 6, 1) } +
            byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4)
        dns.store(answer, "discord.com" to 1)
        val seeds = listOf(Dns.query("discord.com"), answer, hello("discord.com"), ByteArray(0))
        fun feed(b: ByteArray) {
            Dns.question(b)?.let { key ->
                Dns.empty(b)
                dns.cached(b, key)
                if (b.size >= 12) dns.store(b, key)
                dns.cached(Dns.query(key.first), key)
            }
            if (b.size >= 12) Dns.addresses(b)
            Desync.sni(b)
            for (t in Desync.TECHNIQUES) Desync.plan(b, t)
            if (b.size >= 20) Desync.opensCall(b, 0, b.size)
        }
        for (s in seeds) for (n in 0..s.size) feed(s.copyOf(n))
        repeat(200_000) {
            val b = seeds[rnd.nextInt(seeds.size)].let { s -> s.copyOf(rnd.nextInt(s.size + 8)) }
            repeat(rnd.nextInt(6)) { if (b.isNotEmpty()) b[rnd.nextInt(b.size)] = rnd.nextInt().toByte() }
            feed(b)
        }
    }

    /** A resolver's answer is stored only under the name it is about. */
    @Test fun anAnswerForAnotherNameIsNotCached() {
        val dns = Dns({ emptyList() })
        val forged = Dns.empty(Dns.query("evil.example")).also { Packets.p16(it, 6, 1) } +
            byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 6, 6, 6, 6)
        dns.store(forged, "bank.example" to 1)
        assertNull(dns.cached(Dns.query("bank.example"), "bank.example" to 1))
    }

    @Test fun dnsCache() {
        val dns = Dns({ emptyList() }); val key = "discord.com" to 1
        val answer = Dns.empty(Dns.query("discord.com")).also { Packets.p16(it, 6, 1) } +
            byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4)
        dns.store(answer, key, 0)
        val q = Dns.query("DISCORD.com").also { it[1] = 7 }
        val hit = dns.cached(q, key, 20_000)!!
        assertArrayEquals(q.copyOfRange(12, q.size), hit.copyOfRange(12, q.size))
        assertEquals(7, hit[1].toInt()); assertEquals(40, Packets.i32(hit, hit.size - 10))
        assertEquals("1.2.3.4", Dns.addresses(hit).single().hostAddress)
        assertNull(dns.cached(q, key, 60_000)); assertNull(dns.cached(q, key, -1000))
        assertNull(dns.cached(q, "discord.com" to 16, 0))
        dns.store(Dns.empty(q), "empty" to 1, 0); assertNull(dns.cached(q, "empty" to 1, 0))
        dns.forget(); assertNull(dns.cached(q, key, 0))
    }

    @Test fun options() {
        assertEquals(Desync.TECHNIQUES - "none", Options.TECHNIQUES)
        val some = setOf("discord.com", "bbc.co.uk")
        for (h in listOf("discord.com", "GATEWAY.discord.com", "www.bbc.co.uk")) assertTrue(h, Options.covers(some, h))
        for (h in listOf("notdiscord.com", "com", "co.uk", "", "discord.com.evil.example", null)) assertFalse("$h", Options.covers(some, h))
        assertTrue(Options.covers(null, null)); assertFalse(Options.covers(emptySet(), "discord.com"))
        assertEquals(listOf("roblox.com", "wattpad.com", "a.b"),
            Options.names(" https://www.Roblox.com/home?x=1, wattpad.com;\nroblox.com  a.b:443 localhost . "))
        val dns = Dns({ emptyList() })
        dns.prefer("9.9.9.9"); assertEquals(listOf("9.9.9.9", "1.1.1.1", "8.8.8.8"), dns.order)
        dns.prefer(null); assertEquals(Options.RESOLVERS, dns.order)
        dns.prefer("6.6.6.6"); assertEquals(Options.RESOLVERS, dns.order)          // never one we do not know
    }

    @Test fun journal() {
        Journal.clear()
        Journal.add("a.example", Journal.PASS, 1); Journal.add("a.example", Journal.PASS, 2)
        Journal.add("a.example", Journal.BYPASS, 3); Journal.add("a.example", Journal.PASS, 4)
        assertEquals(listOf("pass 1 4", "bypass 1 3", "pass 2 2"), Journal.all().map { "${it.act} ${it.n} ${it.at}" })
        repeat(1000) { Journal.add("$it.example", Journal.FAIL) }
        assertEquals(300, Journal.all().size); assertEquals("999.example", Journal.all().first().host)
        val seen = Journal.version
        Journal.clear()
        assertTrue(Journal.all().isEmpty() && Journal.version != seen)
    }

    @Test fun fifo() {
        val f = Fifo(); var next = 0; var read = 0
        val r = java.util.Random(1)
        repeat(3000) {
            val n = r.nextInt(3000)
            f.append(ByteArray(n) { (next++ % 251).toByte() }, 0, n)
            val take = r.nextInt(f.size + 1)
            val out = ByteArray(take); f.copy(0, out, 0, take)
            for (b in out) assertEquals((read++ % 251).toByte(), b)
            f.drop(take)
        }
        assertEquals(next - read, f.size)
    }
}
