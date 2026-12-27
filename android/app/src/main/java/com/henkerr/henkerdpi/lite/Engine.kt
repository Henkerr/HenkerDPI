package com.henkerr.henkerdpi.lite

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.henkerr.henkerdpi.lite.Packets.ACK
import com.henkerr.henkerdpi.lite.Packets.FIN
import com.henkerr.henkerdpi.lite.Packets.PSH
import com.henkerr.henkerdpi.lite.Packets.RST
import com.henkerr.henkerdpi.lite.Packets.SYN
import java.io.FileDescriptor
import java.io.IOException
import java.io.UncheckedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Turns the packets of the tunnel back into ordinary sockets.
 *
 * The tunnel hands over raw IP packets, but an app without root can only send
 * through sockets. So each TCP connection an app opens is terminated here and
 * reopened to the same server, which is also what makes the bypass possible: this
 * side decides how the ClientHello is framed. Nothing goes to a server of ours.
 *
 * Banks and government sites often refuse a reshaped ClientHello, so no site is
 * reshaped until the line has blocked it: the first try goes out as the app wrote it,
 * and when no ServerHello comes back the connection is reopened the other way, unseen
 * by the app. What worked is remembered per host until the network changes.
 *
 * All connection state belongs to one thread, [loop]. The reader only queues
 * packets, and the DNS workers only write finished answers.
 */
class Engine(
    private val tun: FileDescriptor,
    private val dns: Dns,
    private val technique: () -> String,
    private val sites: () -> Set<String>?,             // the only ones to reshape; null means all
    private val onBypass: () -> Unit,
) {
    private val selector = Selector.open()
    private val inbox = ArrayBlockingQueue<ByteArray>(1024)
    private val woken = AtomicBoolean()
    private val resetAll = AtomicBoolean()
    @Volatile private var running = true
    private val gate = Any()
    private var closed = false                         // guarded by gate
    private val quit = Os.pipe()                       // wakes the reader, which otherwise sleeps

    private val tcp = HashMap<Key, Tcp>()
    private val udp = LinkedHashMap<Int, Udp>(16, 0.75f, true)
    private val dirty = LinkedHashSet<Tcp>()
    private val blocked = HashSet<String>()            // hosts that needed reshaping on this network
    private var held = 0L                              // bytes waiting for apps, all connections together
    private var starved = false                        // some connection stopped reading because of it
    private val io = ByteBuffer.allocateDirect(64 * 1024)
    private val dnsPool = ThreadPoolExecutor(2, 24, 20, TimeUnit.SECONDS, SynchronousQueue())

    private val threads = listOf(Thread(::read, "tun-read"), Thread(::loop, "engine"))

    fun start() = threads.forEach { it.start() }

    /** Returns once nothing uses the tunnel's descriptor any more. */
    fun stop() {
        running = false
        selector.wakeup()
        Os.write(quit[1], byteArrayOf(1), 0, 1)
        threads.forEach { it.join(3000) }
        quit.forEach { Os.close(it) }
        dnsPool.shutdownNow()
        synchronized(gate) { closed = true }           // a late DNS answer must not reach a closed descriptor
    }

    /** The phone changed networks: every open socket belongs to the old one. */
    fun networkChanged() {
        resetAll.set(true)
        selector.wakeup()
    }

    // ---- tunnel I/O ----

    private fun read() {
        val buf = ByteArray(32 * 1024)
        val poll = arrayOf(tun, quit[0]).map {
            StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
        }.toTypedArray()
        while (running) try {
            Os.poll(poll, -1)
            while (running) {
                val n = Os.read(tun, buf, 0, buf.size)
                if (n <= 0) break
                val packet = buf.copyOf(n)
                while (running && !inbox.offer(packet, 200, TimeUnit.MILLISECONDS)) Unit
                if (woken.compareAndSet(false, true)) selector.wakeup()
            }
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) return
        }
    }

    private fun write(packet: ByteArray) {
        try {
            synchronized(gate) { if (!closed) Os.write(tun, packet, 0, packet.size) }
        } catch (_: ErrnoException) {
            // full or closing: TCP retransmits, UDP is allowed to lose packets
        } catch (_: IOException) {
        }
    }

    // ---- event loop ----

    private fun loop() {
        var lastSweep = now()
        while (running) {
            selector.select(nextTimeout())
            woken.set(false)
            if (resetAll.getAndSet(false)) {
                tcp.values.toList().forEach { it.abort(told = true) }
                udp.values.forEach { it.close() }
                udp.clear()
                blocked.clear()
            }
            var budget = inbox.size + 64
            while (budget-- > 0) {
                val p = inbox.poll() ?: break
                try { packet(p) } catch (_: IndexOutOfBoundsException) { /* malformed */ }
                catch (_: IOException) { /* no socket left: the app repeats its SYN */ }
            }
            val keys = selector.selectedKeys().iterator()
            while (keys.hasNext()) {
                val key = keys.next(); keys.remove()
                if (!key.isValid) continue
                when (val a = key.attachment()) {
                    is Tcp -> a.ready(key)
                    is Udp -> a.ready()
                }
            }
            val now = now()
            tcp.values.toList().forEach { it.tick(now) }
            dirty.toList().also { dirty.clear() }.forEach { it.flush() }
            if (starved && held < TOTAL_BUFFER) {
                starved = false
                tcp.values.forEach { it.interest() }
            }
            if (now - lastSweep > 5000) {
                lastSweep = now
                udp.values.filter { now - it.used > UDP_IDLE }.forEach { it.close(); udp.remove(it.port) }
            }
            if (inbox.isNotEmpty()) selector.wakeup()
        }
        tcp.values.toList().forEach { it.abort(told = true) }
        udp.values.forEach { it.close() }
        selector.close()
    }

    /** Sleep until something is due. Idle connections must not wake the phone. */
    private fun nextTimeout(): Long {
        var due = tcp.values.minOfOrNull { it.deadline() } ?: Long.MAX_VALUE
        if (udp.isNotEmpty()) due = minOf(due, now() + UDP_IDLE / 2)
        return if (due == Long.MAX_VALUE) 0 else (due - now()).coerceAtLeast(1)       // 0: no limit
    }

    private fun packet(p: ByteArray) {
        if (p.size < 28 || p[0].toInt() shr 4 != 4) return
        if (Packets.u16(p, 6) and 0x3fff != 0) return            // IP fragment
        val head = (Packets.u8(p, 0) and 15) * 4
        when (Packets.u8(p, 9)) {
            Packets.TCP -> tcpPacket(p, head)
            Packets.UDP -> udpPacket(p, head)
        }
    }

    // ---- UDP ----

    private fun udpPacket(p: ByteArray, h: Int) {
        val src = Packets.i32(p, 12); val dst = Packets.i32(p, 16)
        val sport = Packets.u16(p, h); val dport = Packets.u16(p, h + 2)
        val end = h + Packets.u16(p, h + 4)
        if (end > p.size || end < h + 8) return
        when (dport) {
            // Every resolver, not just ours: a DPI that forges DNS does it for all of them.
            53 -> {
                val query = p.copyOfRange(h + 8, end)
                try {
                    dnsPool.execute {
                        dns.answer(query)?.let { write(Packets.udp(dst, 53, src, sport, it)) }
                    }
                } catch (_: RejectedExecutionException) {
                    // saturated: the app asks again
                }
            }
            // QUIC hides nothing this can reshape. Refused, apps fall back to TCP at once.
            443 -> write(Packets.unreachable(p))
            else -> {
                val flow = udp[sport] ?: openUdp(src, sport) ?: return
                // A call names no site; Discord's are the ones that get cut.
                if (Desync.opensCall(p, h + 8, end - h - 8) && technique() != "none" && !Routes.isLocal(dst) &&
                    Options.covers(sites(), "discord.media"))
                    flow.decoy(dst, dport)
                flow.send(ByteBuffer.wrap(p, h + 8, end - h - 8), dst, dport)
            }
        }
    }

    private fun openUdp(src: Int, port: Int): Udp? = try {
        if (udp.size >= MAX_UDP) udp.entries.first().let { it.value.close(); udp.remove(it.key) }
        Udp(src, port).also { udp[port] = it }
    } catch (_: IOException) {
        null
    }

    /** One local port, any number of peers: what voice calls and games expect of a NAT. */
    private inner class Udp(val app: Int, val port: Int) {
        val channel: DatagramChannel = DatagramChannel.open().apply { configureBlocking(false) }
        var used = now()

        init {
            channel.register(selector, SelectionKey.OP_READ, this)
        }

        private val decoyed = HashMap<Long, Int>()

        fun decoy(dst: Int, dport: Int) {
            val peer = dst.toLong() shl 16 or dport.toLong()
            val round = decoyed[peer] ?: 0
            if (round >= Desync.DECOY_ROUNDS || decoyed.size > 64) return
            decoyed[peer] = round + 1
            if (round == 0) Journal.add("${Packets.ipText(dst)}:$dport", Journal.BYPASS)
            repeat(Desync.DECOYS) { send(ByteBuffer.allocate(Desync.DECOY_SIZE), dst, dport) }
        }

        fun send(data: ByteBuffer, dst: Int, dport: Int) {
            used = now()
            try {
                channel.send(data, InetSocketAddress(InetAddress.getByAddress(Packets.ipBytes(dst)), dport))
            } catch (_: IOException) {
            }
        }

        fun ready() {
            used = now()
            try {
                repeat(64) {
                    io.clear()
                    val from = channel.receive(io) as InetSocketAddress? ?: return
                    val ip = from.address.address
                    if (ip.size != 4) return@repeat
                    io.flip()
                    val data = ByteArray(io.remaining()).also { io.get(it) }
                    if (data.size <= MTU - 28)
                        write(Packets.udp(Packets.i32(ip, 0), from.port, app, port, data))
                }
            } catch (_: IOException) {
            }
        }

        fun close() = try { channel.close() } catch (_: IOException) { }
    }

    // ---- TCP ----

    private data class Key(val sport: Int, val dst: Int, val dport: Int)

    private fun tcpPacket(p: ByteArray, h: Int) {
        val src = Packets.i32(p, 12); val dst = Packets.i32(p, 16)
        val sport = Packets.u16(p, h); val dport = Packets.u16(p, h + 2)
        val seq = Packets.i32(p, h + 4); val ack = Packets.i32(p, h + 8)
        val data = h + (Packets.u8(p, h + 12) shr 4) * 4
        val flags = Packets.u8(p, h + 13)
        val key = Key(sport, dst, dport)
        val flow = tcp[key]
        if (flow != null && !(flags and SYN != 0 && flow.isNewConnection(seq))) {
            flow.receive(seq, ack, flags, Packets.u16(p, h + 14), p, data)
            return
        }
        flow?.close()
        if (flags and RST != 0) return
        if (flags and SYN == 0 || flags and ACK != 0 || dst == GATEWAY || tcp.size >= MAX_TCP) {
            val len = p.size - data + (flags shr 1 and 1) + (flags and 1)
            write(
                if (flags and ACK != 0) Packets.tcp(dst, dport, src, sport, ack, 0, RST, 0)
                else Packets.tcp(dst, dport, src, sport, 0, seq + len, RST or ACK, 0)
            )
            return
        }
        var mss = 536; var scale = -1
        var o = h + 20
        while (o < data) when (Packets.u8(p, o)) {
            0 -> o = data
            1 -> o++
            else -> {
                if (p[o].toInt() == 2) mss = Packets.u16(p, o + 2)
                if (p[o].toInt() == 3) scale = Packets.u8(p, o + 2)
                o += maxOf(2, Packets.u8(p, o + 1))
            }
        }
        Tcp(key, src, seq, mss.coerceIn(256, MTU - 40), scale).also { tcp[key] = it; it.connect() }
    }

    private inner class Tcp(val key: Key, val app: Int, val isn: Int, val mss: Int, val scale: Int) {
        private var channel: SocketChannel = SocketChannel.open()
        private var linked = false                     // the server side is connected
        private var dialled = now()
        private var selection: SelectionKey? = null
        private var open = false
        private var gone = false

        // Until the server answers the ClientHello, everything needed to try again.
        private var trial: Fifo? = null
        private var helloSize = 0
        private var host = ""
        private var attempt = "none"
        private var other: String? = null              // what to try if this fails
        private var asked = 0L

        // For the log, where each connection appears once.
        private var place = Packets.ipText(key.dst) + if (key.dport == 443) "" else ":${key.dport}"
        private var tls = false
        private var told = false

        // app -> server
        private var rcvNxt = isn + 1
        private var hello: Fifo? = Fifo()              // first bytes, until they can be reshaped
        private var helloSince = 0L
        private val up = ArrayDeque<ByteBuffer>()
        private val upMeta = ArrayDeque<Desync.Chunk>()
        private var upBytes = 0
        private var appFin = false
        private var upShut = false
        private var ttlLowered = false
        var holdUntil = Long.MAX_VALUE; private set
        private var advertised = 0

        // server -> app
        private val iss = Random.nextInt()
        private var sndUna = iss
        private var sndNxt = iss
        private val down = Fifo()                      // starts at sndUna
        private var appWindow = 0
        private var serverEof = false
        private var finSent = false
        private var ackDue = false
        private var dupAcks = 0
        private var progress = now()
        private var rto = RTO_MIN

        fun isNewConnection(seq: Int) = seq != isn

        fun connect() = try {
            channel.configureBlocking(false)
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            channel.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
            selection = channel.register(selector, SelectionKey.OP_CONNECT, this)
            channel.connect(InetSocketAddress(InetAddress.getByAddress(Packets.ipBytes(key.dst)), key.dport))
            Unit
        } catch (_: IOException) {
            abort()
        }

        fun ready(k: SelectionKey) {
            try {
                if (k.isConnectable && channel.finishConnect()) {
                    linked = true
                    if (!open) { open = true; synAck() }
                    interest()
                    return
                }
                if (k.isReadable) pull()
                if (!gone && k.isValid && k.isWritable) push()
            } catch (_: IOException) {
                broken()
            }
        }

        private fun broken() { if (!retry()) abort() }

        /** Reopen to the same server and send the same bytes framed the other way. */
        private fun retry(): Boolean {
            val sent = trial?.peek(); val next = other
            if (gone || sent == null || next == null) return false
            other = null
            up.clear(); upMeta.clear(); upBytes = 0
            holdUntil = Long.MAX_VALUE; ttlLowered = false; upShut = false; serverEof = false
            linked = false; dialled = now()
            try {
                channel.close()
                channel = SocketChannel.open()
            } catch (_: IOException) {
                return false
            }
            attempt = next
            Desync.plan(sent.copyOf(helloSize), next).forEach(::enqueue)
            if (sent.size > helloSize) enqueue(Desync.Chunk(sent.copyOfRange(helloSize, sent.size)))
            connect()
            return true
        }

        /** The server's first byte: a handshake record means the ClientHello got through. */
        private fun answered(first: Byte): Boolean {
            if (first.toInt() != 0x16 && other != null) return false
            if (first.toInt() == 0x16) {
                if (attempt == "none") blocked -= host
                else { if (blocked.size > 4096) blocked.clear(); blocked += host; onBypass() }
            }
            trial = null; other = null
            return true
        }

        private fun tell(act: String) {
            if (!told) Journal.add(place, act)
            told = true
        }

        private fun synAck() {
            val options =
                if (scale >= 0) byteArrayOf(2, 4, 0, 0, 1, 3, 3, WINDOW_SCALE.toByte())
                else byteArrayOf(2, 4, 0, 0)
            Packets.p16(options, 2, MTU - 40)
            advertised = 65535
            write(Packets.tcp(key.dst, key.dport, app, key.sport, iss, rcvNxt, SYN or ACK, 65535, options))
            sndNxt = iss + 1
        }

        fun receive(seq: Int, ack: Int, flags: Int, window: Int, p: ByteArray, from: Int) {
            if (flags and RST != 0) return close()
            if (!open) return                          // still connecting: the app repeats its SYN
            if (flags and SYN != 0) return synAck()
            if (flags and ACK != 0) acked(ack, window, p.size > from || flags and FIN != 0)
            if (gone) return

            val len = p.size - from
            val skip = rcvNxt - seq                    // >0: partly or fully repeated
            if (len > 0) {
                ackDue = true
                if (skip in 0 until len && !appFin) {
                    val fresh = minOf(len - skip, RECEIVE_BUFFER - buffered())
                    if (fresh > 0) {
                        rcvNxt += fresh
                        accept(p, from + skip, fresh)
                    }
                }
            }
            if (flags and FIN != 0) {
                ackDue = true
                if (!appFin && seq + len == rcvNxt) {
                    appFin = true
                    rcvNxt++
                    releaseHello("none")
                }
            }
            if (!gone) try { push() } catch (_: IOException) { return broken() }
            dirty += this
        }

        private fun acked(ack: Int, window: Int, carriesData: Boolean) {
            val n = ack - sndUna
            if (n < 0 || n > sndNxt - sndUna) return
            val scaled = if (scale >= 0) window shl minOf(scale, 14) else window
            if (n > 0) {
                val syn = if (sndUna == iss) 1 else 0
                val done = minOf(n - syn, down.size)
                down.drop(done); held -= done
                sndUna = ack
                progress = now(); rto = RTO_MIN; dupAcks = 0
            } else if (!carriesData && sndNxt != sndUna && scaled == appWindow && ++dupAcks == 3) {
                rewind()
            }
            appWindow = scaled
            if (finSent && ack == sndNxt && appFin) close()
        }

        private fun rewind() {
            if (sndUna == iss) return
            sndNxt = sndUna
            finSent = false
            progress = now()
            dirty += this
        }

        private fun buffered() = upBytes + (hello?.size ?: 0)

        private fun accept(p: ByteArray, from: Int, len: Int) {
            val first = hello
            if (first == null) {
                enqueue(Desync.Chunk(p.copyOfRange(from, from + len)))
                trial?.append(p, from, len)
                return
            }
            if (first.size == 0) helloSince = now()
            first.append(p, from, len)
            // A ClientHello often spans packets; where to cut is only known once it is whole.
            val need = Desync.recordLength(first.peek())
            if (need == -1 || (need > 0 && first.size >= need) || first.size > 65535)
                releaseHello(if (Routes.isLocal(key.dst)) "none" else technique())
        }

        private fun releaseHello(wanted: String) {
            val first = hello?.peek() ?: return
            hello = null
            if (first.isEmpty()) return
            val name = Desync.sni(first)
            if (name != null) place = name
            tls = Desync.recordLength(first) > 0
            val technique = if (Options.covers(sites(), name)) wanted else "none"
            attempt = technique
            if (technique != "none" && Desync.recordLength(first) > 0) {
                host = name ?: key.dst.toString()
                if (host in blocked) other = "none" else { attempt = "none"; other = technique }
                trial = Fifo().also { it.append(first, 0, first.size) }
                helloSize = first.size
                asked = now()
            }
            Desync.plan(first, attempt).forEach(::enqueue)
        }

        private fun enqueue(c: Desync.Chunk) {
            up += ByteBuffer.wrap(c.data)
            upMeta += c
            upBytes += c.data.size
            if (up.size == 1 && c.delay > 0) holdUntil = now() + c.delay
        }

        /** Write queued bytes to the server. */
        private fun push() {
            if (!linked) return
            while (up.isNotEmpty() && holdUntil == Long.MAX_VALUE) {
                val buf = up.first(); val meta = upMeta.first()
                if (meta.ttl > 0 != ttlLowered) setTtl(meta.ttl)
                val n = if (meta.urgent) channel.socket().sendUrgent(buf) else channel.write(buf)
                upBytes -= n
                if (buf.hasRemaining()) break
                up.removeFirst(); upMeta.removeFirst()
                val next = upMeta.firstOrNull()
                if (next != null && next.delay > 0) holdUntil = now() + next.delay
                if (ttlLowered) setTtl(0)
            }
            if (up.isEmpty() && appFin && !upShut) {
                upShut = true
                channel.shutdownOutput()
            }
            // The app may be waiting for room that an earlier, small window denied it.
            if (advertised < mss && RECEIVE_BUFFER - buffered() >= RECEIVE_BUFFER / 2) {
                ackDue = true
                dirty += this
            }
            interest()
        }

        private fun setTtl(ttl: Int) {
            ttlLowered = ttl > 0
            try {
                // A duplicate descriptor: the option lands on the same socket.
                channel.socket().duplicate().use {
                    Os.setsockoptInt(
                        it.fileDescriptor, OsConstants.IPPROTO_IP, OsConstants.IP_TTL,
                        if (ttl > 0) ttl else 64
                    )
                }
            } catch (_: ErrnoException) {
            }
        }

        /** Read from the server while the app has room to take it. */
        private fun pull() {
            io.clear()
            io.limit(minOf(io.capacity(), SEND_BUFFER - down.size).coerceAtLeast(0))
            if (io.hasRemaining()) {
                val n = channel.read(io)
                if (n < 0) { if (retry()) return; serverEof = true; if (hello == null) tell(Journal.FAIL) }
                else {
                    io.flip()
                    if (n > 0 && trial != null && !answered(io.get(0)) && retry()) return
                    if (n > 0 && !told) tell(when {
                        !tls -> Journal.PASS
                        io.get(0).toInt() != 0x16 -> Journal.FAIL
                        else -> if (attempt == "none") Journal.PASS else Journal.BYPASS
                    })
                    down.append(io); held += n
                }
                dirty += this
            }
            interest()
        }

        fun interest() {
            val k = selection ?: return
            if (gone || !k.isValid || !linked) return
            var ops = 0
            if (!serverEof && down.size < SEND_BUFFER) {
                if (held < TOTAL_BUFFER) ops = ops or SelectionKey.OP_READ else starved = true
            }
            if (up.isNotEmpty() && holdUntil == Long.MAX_VALUE) ops = ops or SelectionKey.OP_WRITE
            if (k.interestOps() != ops) k.interestOps(ops)
        }

        /** Send the app whatever is due: data its window allows, a FIN, or a bare ACK. */
        fun flush() {
            if (gone || !open) return
            while (sndUna != iss && !finSent) {
                val sent = sndNxt - sndUna
                val n = minOf(mss, down.size - sent, appWindow - sent)
                if (n <= 0) break
                if (sent == 0) progress = now()
                val last = sent + n == down.size
                segment(if (last) PSH or ACK else ACK, n, sent)
                sndNxt += n
            }
            if (serverEof && !finSent && sndUna != iss && sndNxt - sndUna == down.size) {
                if (sndNxt == sndUna) progress = now()
                segment(FIN or ACK, 0, 0)
                sndNxt++
                finSent = true
            }
            if (ackDue) segment(ACK, 0, 0)
            interest()
        }

        private fun segment(flags: Int, len: Int, at: Int) {
            ackDue = false
            val room = RECEIVE_BUFFER - buffered()
            val window = if (scale >= 0) minOf(65535, room shr WINDOW_SCALE) else minOf(65535, room)
            advertised = if (scale >= 0) window shl WINDOW_SCALE else window
            write(Packets.tcp(key.dst, key.dport, app, key.sport, sndNxt, rcvNxt, flags, window, payload = len) { b, o ->
                if (len > 0) down.copy(at, b, o, len)
            })
        }

        /** When [tick] next has something to do. */
        fun deadline(): Long = when {
            !linked -> dialled + CONNECT_TIMEOUT + 1
            else -> minOf(
                holdUntil,
                if (other != null) asked + ANSWER_WAIT + 1 else Long.MAX_VALUE,
                if ((hello?.size ?: 0) > 0) helloSince + HELLO_WAIT + 1 else Long.MAX_VALUE,
                if (sndNxt != sndUna) progress + rto + 1 else Long.MAX_VALUE,
            )
        }

        fun tick(now: Long) {
            if (gone) return
            if (!linked) {
                if (now - dialled > CONNECT_TIMEOUT) abort()
                return
            }
            if (other != null && now - asked > ANSWER_WAIT && retry()) return
            if (holdUntil <= now) {
                holdUntil = Long.MAX_VALUE
                try { push() } catch (_: IOException) { return broken() }
            }
            if (hello != null && hello!!.size > 0 && now - helloSince > HELLO_WAIT) {
                releaseHello("none")
                try { push() } catch (_: IOException) { return broken() }
            }
            if (sndNxt != sndUna && now - progress > rto) {
                if (now - progress > GIVE_UP || rto > GIVE_UP) return abort()
                rto *= 2
                if (sndUna == iss) { synAck(); progress = now } else rewind()
            }
        }

        /** [told]: cut by us, which says nothing about the site. */
        fun abort(told: Boolean = false) {
            if (gone) return
            if (!told && (!linked || hello == null)) tell(Journal.FAIL)
            write(
                if (open) Packets.tcp(key.dst, key.dport, app, key.sport, sndNxt, rcvNxt, RST or ACK, 0)
                else Packets.tcp(key.dst, key.dport, app, key.sport, 0, rcvNxt, RST or ACK, 0)
            )
            close()
        }

        fun close() {
            if (gone) return
            gone = true
            held -= down.size
            holdUntil = Long.MAX_VALUE
            if (tcp[key] === this) tcp.remove(key)
            try { channel.close() } catch (_: IOException) { }
        }
    }

    companion object {
        const val MTU = 8500
        val GATEWAY = Packets.ip("198.18.0.1")
        private const val WINDOW_SCALE = 3
        private const val RECEIVE_BUFFER = 256 * 1024
        private const val SEND_BUFFER = 256 * 1024
        private const val TOTAL_BUFFER = 32 * 1024 * 1024
        private const val MAX_TCP = 2048
        private const val MAX_UDP = 512
        private const val UDP_IDLE = 120_000L
        private const val CONNECT_TIMEOUT = 20_000L
        private const val HELLO_WAIT = 3_000L
        private const val ANSWER_WAIT = 3_000L             // some lines drop a blocked name silently
        private const val RTO_MIN = 600L
        private const val GIVE_UP = 60_000L

        private fun now() = System.nanoTime() / 1_000_000
    }
}

/** Before Android 10 fromSocket() hands out the socket's own descriptor, and closing that closes the socket. */
internal fun Socket.duplicate(): ParcelFileDescriptor {
    if (Build.VERSION.SDK_INT < 29) throw SocketException("needs Android 10")
    return try { ParcelFileDescriptor.fromSocket(this) } catch (e: UncheckedIOException) { throw SocketException(e.message) }
}

/** Writes all of [data] plus one urgent junk byte in a single segment, or nothing. */
internal fun Socket.sendUrgent(data: ByteBuffer): Int = duplicate().use {
    val n = data.remaining()
    val out = ByteArray(n + 1) { i -> if (i < n) data.get(data.position() + i) else 'a'.code.toByte() }
    val sent = try {
        Os.sendto(it.fileDescriptor, out, 0, out.size, OsConstants.MSG_OOB, null, 0)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.EAGAIN) return@use 0
        throw SocketException(e.message)
    }
    if (sent != out.size) throw SocketException("urgent data cut short")
    data.position(data.limit())
    n
}

/** A byte queue that grows as needed. */
class Fifo {
    private var buf = ByteArray(0)
    private var start = 0
    var size = 0; private set

    private fun room(n: Int) {
        if (start + size + n <= buf.size) return
        val target = if (size + n <= buf.size / 2) buf else ByteArray(maxOf(4096, (size + n) * 2))
        buf.copyInto(target, 0, start, start + size)
        buf = target; start = 0
    }

    fun append(b: ByteArray, from: Int, len: Int) {
        room(len); b.copyInto(buf, start + size, from, from + len); size += len
    }

    fun append(b: ByteBuffer) {
        val n = b.remaining()
        room(n); b.get(buf, start + size, n); size += n
    }

    fun drop(n: Int) {
        start += n; size -= n
        if (size == 0) { start = 0; if (buf.size > 64 * 1024) buf = ByteArray(0) }
    }

    fun copy(at: Int, to: ByteArray, off: Int, len: Int) = buf.copyInto(to, off, start + at, start + at + len)
    fun peek(): ByteArray = buf.copyOfRange(start, start + size)
}
