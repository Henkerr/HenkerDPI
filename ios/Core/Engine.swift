import Foundation

/// Turns the packets of the tunnel back into ordinary sockets.
///
/// The same design as android/…/Engine.kt: each TCP connection an app opens is
/// terminated here and reopened to the same server, so this side decides how the
/// ClientHello is framed. Nothing goes to a server of ours.
///
/// Banks and government sites often refuse a reshaped ClientHello, so no site is
/// reshaped until the line has blocked it: the first try goes out as the app wrote it,
/// and when no ServerHello comes back the connection is reopened the other way, unseen
/// by the app. What worked is remembered per host until the network changes.
///
/// All connection state belongs to one thread, `loop`. iOS stops a tunnel that
/// uses more than 50 MB, which is why the buffers are smaller than Android's.
final class Engine: @unchecked Sendable {
    /// Fewer, larger packets cost less battery. 4064 is the most a tunnel interface
    /// passes in one 4096-byte buffer after its own header.
    static let mtu = 4064
    static let gateway = Packets.ip("198.18.0.1")
    private static let windowScale = 2
    private static let receiveBuffer = 64 * 1024
    private static let sendBuffer = 96 * 1024
    private static let totalBuffer = 6 * 1024 * 1024
    private static let maxTCP = 512, maxUDP = 128
    private static let udpIdle = 120.0, connectTimeout = 20.0, helloWait = 3.0
    private static let answerWait = 3.0                // some lines drop a blocked name silently
    private static let rtoMin = 0.6, giveUp = 60.0

    let journal = Journal()
    private let dns: Dns
    private let output: ([Bytes]) -> Void
    private let isLocal: (UInt32) -> Bool
    private let lock = NSLock()
    private var inbox: [Bytes] = [], answers: [Bytes] = []
    private var running = true, resetAll = false, pendingDns = 0
    private var _technique = Desync.techniques[0], _bypassed = 0, _sites: Set<String>?
    private var wake: [Int32] = [0, 0]
    private let finished = DispatchSemaphore(value: 0)

    private var tcp: [Key: Tcp] = [:]
    private var udp: [Int: Udp] = [:]
    private var out: [Bytes] = []
    private var buffered = 0
    private var blockedHosts: Set<String> = []         // needed reshaping on this network
    private var io = Bytes(repeating: 0, count: 64 * 1024)

    var technique: String {
        get { lock.withLock { _technique } }
        set { lock.withLock { _technique = newValue } }
    }
    var bypassed: Int { lock.withLock { _bypassed } }
    /// The only sites to reshape; nil means all of them.
    var sites: Set<String>? {
        get { lock.withLock { _sites } }
        set { lock.withLock { _sites = newValue } }
    }

    /// `output` receives finished packets, always from the engine's own thread.
    init(dns: Dns, isLocal: @escaping (UInt32) -> Bool = Routes.isLocal, output: @escaping ([Bytes]) -> Void) {
        self.dns = dns
        self.isLocal = isLocal
        self.output = output
        pipe(&wake)
        wake.forEach { _ = fcntl($0, F_SETFL, O_NONBLOCK) }
    }

    /// Not in `loop`: a late `poke` would write to a pipe without a reader, which kills the process.
    deinit { wake.forEach { close($0) } }

    func start() {
        let t = Thread { [self] in loop(); finished.signal() }
        t.name = "engine"; t.qualityOfService = .userInitiated
        t.start()
    }

    func stop() {
        lock.withLock { running = false }
        poke()
        finished.wait()
    }

    func input(_ packets: [Bytes]) {
        lock.withLock {
            // Dropping under overload is what a real link does; TCP recovers.
            if inbox.count < 4096 { inbox += packets }
        }
        poke()
    }

    /// The phone changed networks: every open socket belongs to the old one.
    func networkChanged() {
        lock.withLock { resetAll = true }
        poke()
    }

    private func poke() { _ = write(wake[1], [1], 1) }

    // MARK: event loop

    private func loop() {
        var fds: [pollfd] = [], owners: [AnyObject?] = []
        while true {
            fds.removeAll(keepingCapacity: true); owners.removeAll(keepingCapacity: true)
            fds.append(pollfd(fd: wake[0], events: Int16(POLLIN), revents: 0)); owners.append(nil)
            var due = udp.isEmpty ? Double.infinity : Sockets.now() + Self.udpIdle / 2
            for t in tcp.values {
                fds.append(pollfd(fd: t.fd, events: t.events, revents: 0)); owners.append(t)
                due = min(due, t.deadline)
            }
            for u in udp.values { fds.append(pollfd(fd: u.fd, events: Int16(POLLIN), revents: 0)); owners.append(u) }

            let wait = due == .infinity ? -1 : Int32(max(1, ((due - Sockets.now()) * 1000).rounded(.up)))
            poll(&fds, nfds_t(fds.count), wait)
            if fds[0].revents != 0 { while read(wake[0], &io, 512) == 512 {} }

            let (go, reset, packets, ready) = lock.withLock { () -> (Bool, Bool, [Bytes], [Bytes]) in
                defer { inbox.removeAll(keepingCapacity: true); answers.removeAll(); resetAll = false }
                return (running, resetAll, inbox, answers)
            }
            if reset || !go {
                tcp.values.forEach { $0.abort(told: true) }
                udp.values.forEach { close($0.fd) }
                udp.removeAll()
                blockedHosts.removeAll()
            }
            if !go { flush(); return }

            out += ready
            if !reset {
                for i in 1..<max(1, fds.count) where fds[i].revents != 0 {
                    if let t = owners[i] as? Tcp { t.ready(fds[i].revents) } else { (owners[i] as? Udp)?.ready() }
                }
            }
            packets.forEach(packet)
            let now = Sockets.now()
            for t in tcp.values { t.tick(now); t.flush(); if out.count >= 256 { flush() } }
            for u in udp.values where now - u.used > Self.udpIdle { close(u.fd); udp[u.port] = nil }
            flush()
        }
    }

    private func flush() {
        if out.isEmpty { return }
        autoreleasepool { output(out) }                // this thread never ends, so nothing else frees the packets
        out.removeAll(keepingCapacity: true)
    }

    private func packet(_ p: Bytes) {
        guard p.count >= 28, p[0] >> 4 == 4, Packets.u16(p, 6) & 0x3fff == 0 else { return }
        let h = Int(p[0] & 15) * 4
        if p[9] == Packets.tcp, p.count >= h + 20 { tcpPacket(p, h) }
        if p[9] == Packets.udp, p.count >= h + 8 { udpPacket(p, h) }
    }

    // MARK: UDP

    private func udpPacket(_ p: Bytes, _ h: Int) {
        let src = Packets.u32(p, 12), dst = Packets.u32(p, 16)
        let sport = Packets.u16(p, h), dport = Packets.u16(p, h + 2), end = h + Packets.u16(p, h + 4)
        guard end <= p.count, end >= h + 8 else { return }
        switch dport {
        case 53:        // Every resolver, not just ours: a DPI that forges DNS does it for all of them.
            let query = Bytes(p[(h + 8)..<end])
            guard lock.withLock({ pendingDns < 64 ? { pendingDns += 1; return true }() : false }) else { return }
            Task { [self] in
                let r = await dns.answer(query)
                lock.withLock {
                    pendingDns -= 1
                    if let r, running { answers.append(Packets.udp(dst, 53, src, sport, r[...])) }
                }
                if r != nil, lock.withLock({ running }) { poke() }
            }
        case 443:       // QUIC cannot be reshaped. Refused, apps fall back to TCP at once.
            out.append(Packets.unreachable(p))
        default:
            guard let u = udp[sport] ?? openUdp(src, sport), let (_, addr) = Sockets.address(dst, dport) else { return }
            u.used = Sockets.now()
            if Desync.opensCall(p, h + 8, end - h - 8), technique != "none", !isLocal(dst),
               Options.covers(sites, "discord.media"),     // a call names no site; Discord's are the ones cut
               u.decoy(UInt64(dst) << 16 | UInt64(dport), addr) {
                journal.add("\(Packets.text(dst)):\(dport)", .bypass)
            }
            p.withUnsafeBytes { b in
                _ = Sockets.with(addr) { sendto(u.fd, b.baseAddress! + h + 8, end - h - 8, 0, $0, $1) }
            }
        }
    }

    private func openUdp(_ app: UInt32, _ port: Int) -> Udp? {
        if udp.count >= Self.maxUDP, let old = udp.values.min(by: { $0.used < $1.used }) {
            close(old.fd); udp[old.port] = nil
        }
        guard let (fd, _) = Sockets.open(0x0101_0101, 1, type: SOCK_DGRAM) else { return nil }
        let u = Udp(self, app, port, fd)
        udp[port] = u
        return u
    }

    /// One local port, any number of peers: what voice calls and games expect of a NAT.
    private final class Udp {
        unowned let e: Engine
        let app: UInt32, port: Int, fd: Int32
        var used = Sockets.now()
        init(_ e: Engine, _ app: UInt32, _ port: Int, _ fd: Int32) { self.e = e; self.app = app; self.port = port; self.fd = fd }

        private var decoyed: [UInt64: Int] = [:]

        /// Whether this is the first time for that peer.
        func decoy(_ peer: UInt64, _ addr: Data) -> Bool {
            let round = decoyed[peer] ?? 0
            if round >= Desync.decoyRounds || decoyed.count > 64 { return false }
            decoyed[peer] = round + 1
            for _ in 0..<Desync.decoys {
                _ = Sockets.with(addr) { sendto(fd, Desync.decoy, Desync.decoy.count, 0, $0, $1) }
            }
            return round == 0
        }

        func ready() {
            used = Sockets.now()
            for _ in 0..<64 {
                var from = sockaddr_storage(), len = socklen_t(MemoryLayout<sockaddr_storage>.size)
                let n = withUnsafeMutablePointer(to: &from) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &e.io, e.io.count, 0, $0, &len) }
                }
                if n < 0 { return }
                let a = withUnsafeBytes(of: &from) { Bytes($0.prefix(Int(len))) }
                // Both families keep the port at offset 2; NAT64 puts the IPv4 address last.
                let v4 = from.ss_family == sa_family_t(AF_INET)
                guard n <= 65000, a.count >= (v4 ? 8 : 24) else { continue }
                if n > Engine.mtu - 28 { continue }
                e.out.append(Packets.udp(Packets.u32(a, v4 ? 4 : 20), Packets.u16(a, 2), app, port, e.io[..<n]))
            }
        }
    }

    // MARK: TCP

    private struct Key: Hashable { let sport: Int, dst: UInt32, dport: Int }

    private func tcpPacket(_ p: Bytes, _ h: Int) {
        let src = Packets.u32(p, 12), dst = Packets.u32(p, 16)
        let sport = Packets.u16(p, h), dport = Packets.u16(p, h + 2)
        let seq = Packets.u32(p, h + 4), ack = Packets.u32(p, h + 8)
        let data = h + Int(p[h + 12] >> 4) * 4, flags = Int(p[h + 13])
        guard data <= p.count, data >= h + 20 else { return }
        let key = Key(sport: sport, dst: dst, dport: dport)
        let flow = tcp[key]
        if let flow, !(flags & Packets.syn != 0 && seq != flow.isn) {
            return flow.receive(seq, ack, flags, Packets.u16(p, h + 14), p, data)
        }
        flow?.shut()
        if flags & Packets.rst != 0 { return }
        if flags & Packets.syn == 0 || flags & Packets.ack != 0 || dst == Self.gateway || tcp.count >= Self.maxTCP {
            let len = UInt32(p.count - data + (flags >> 1 & 1) + (flags & 1))
            out.append(flags & Packets.ack != 0
                ? Packets.tcp(dst, dport, src, sport, seq: ack, ack: 0, flags: Packets.rst, window: 0)
                : Packets.tcp(dst, dport, src, sport, seq: 0, ack: seq &+ len, flags: Packets.rst | Packets.ack, window: 0))
            return
        }
        var mss = 536, scale = -1, o = h + 20
        while o < data, p[o] != 0 {
            if p[o] == 1 { o += 1; continue }
            guard o + 1 < data else { break }
            if p[o] == 2, o + 3 < data { mss = Packets.u16(p, o + 2) }
            if p[o] == 3, o + 2 < data { scale = Int(p[o + 2]) }
            o += max(2, Int(p[o + 1]))
        }
        guard let (fd, addr) = Sockets.open(dst, dport, type: SOCK_STREAM) else {
            out.append(Packets.tcp(dst, dport, src, sport, seq: 0, ack: seq &+ 1, flags: Packets.rst | Packets.ack, window: 0))
            return
        }
        let t = Tcp(self, key, src, seq, min(max(mss, 256), Self.mtu - 40), scale, fd)
        tcp[key] = t
        t.connect(addr)
    }

    private final class Tcp {
        unowned let e: Engine
        let key: Key, app: UInt32, isn: UInt32, mss: Int, scale: Int
        private(set) var fd: Int32
        private var open = false, gone = false
        private var linked = false                     // the server side is connected
        private var dialled = Sockets.now()

        // Until the server answers the ClientHello, everything needed to try again.
        private var trial: Bytes?
        private var helloSize = 0, host = "", attempt = "none"
        private var other: String?                     // what to try if this fails
        private var asked = 0.0

        // For the log, where each connection appears once.
        private var place: String
        private var tls = false, told = false

        // app -> server
        private var rcvNxt: UInt32
        private var hello: Bytes? = []                 // first bytes, until they can be reshaped
        private var helloSince = 0.0
        private var up: [Desync.Chunk] = [], upAt = 0, upBytes = 0
        private var appFin = false, upShut = false
        private var hold = Double.infinity
        private var advertised = 0
        private var blocked = false                    // the socket took less than it was given

        // server -> app
        private let iss = UInt32.random(in: 0...UInt32.max)
        private var sndUna: UInt32, sndNxt: UInt32
        private var down = Bytes(), downAt = 0         // unacknowledged bytes start at downAt
        private var appWindow = 0
        private var serverEof = false, finSent = false, ackDue = false
        private var dupAcks = 0, progress = Sockets.now(), rto = Engine.rtoMin

        init(_ e: Engine, _ key: Key, _ app: UInt32, _ isn: UInt32, _ mss: Int, _ scale: Int, _ fd: Int32) {
            self.e = e; self.key = key; self.app = app; self.isn = isn; self.mss = mss; self.scale = scale; self.fd = fd
            rcvNxt = isn &+ 1; sndUna = iss; sndNxt = iss
            place = Packets.text(key.dst) + (key.dport == 443 ? "" : ":\(key.dport)")
        }

        private var outstanding: Int { Int(sndNxt &- sndUna) }
        private var downCount: Int { down.count - downAt }
        private var held: Int { upBytes + (hello?.count ?? 0) }

        var events: Int16 {
            if !linked { return Int16(POLLOUT) }
            var ev = 0
            if !serverEof && downCount < Engine.sendBuffer && e.buffered < Engine.totalBuffer { ev |= Int(POLLIN) }
            if blocked { ev |= Int(POLLOUT) }
            return Int16(ev)
        }

        var deadline: Double {
            if !linked { return dialled + Engine.connectTimeout }
            var d = hold
            if other != nil { d = min(d, asked + Engine.answerWait) }
            if hello?.isEmpty == false { d = min(d, helloSince + Engine.helloWait) }
            if outstanding > 0 { d = min(d, progress + rto) }
            return d
        }

        func connect(_ addr: Data) {
            Sockets.set(fd, IPPROTO_TCP, TCP_NODELAY, 1)
            Sockets.set(fd, SOL_SOCKET, SO_KEEPALIVE, 1)
            let r = Sockets.with(addr) { Darwin.connect(fd, $0, $1) }
            if r != 0 && errno != EINPROGRESS { abort() }
        }

        func ready(_ revents: Int16) {
            if gone { return }
            if !linked {
                if Sockets.error(fd) != 0 || Int32(revents) & POLLOUT == 0 { return abort() }
                linked = true
                if open { return push() }
                open = true
                return synAck()
            }
            if Int32(revents) & (POLLIN | POLLHUP | POLLERR) != 0 { pull() }
            if !gone && Int32(revents) & POLLOUT != 0 { push() }
        }

        private func broken() { if !retry() { abort() } }

        /// Reopen to the same server and send the same bytes framed the other way.
        private func retry() -> Bool {
            guard !gone, let sent = trial, let next = other,
                  let (s, addr) = Sockets.open(key.dst, key.dport, type: SOCK_STREAM) else { return false }
            other = nil
            close(fd)
            fd = s
            up = []; upAt = 0; upBytes = 0
            hold = .infinity; blocked = false; upShut = false; serverEof = false
            linked = false; dialled = Sockets.now()
            attempt = next
            Desync.plan(Bytes(sent[..<helloSize]), next).forEach(enqueue)
            if sent.count > helloSize { enqueue(Desync.Chunk(data: Bytes(sent[helloSize...]))) }
            connect(addr)
            return true
        }

        /// The server's first byte: a handshake record means the ClientHello got through.
        private func answered(_ first: UInt8) -> Bool {
            if first != 0x16, other != nil { return false }
            if first == 0x16 {
                if attempt == "none" { e.blockedHosts.remove(host) } else {
                    if e.blockedHosts.count > 4096 { e.blockedHosts.removeAll() }
                    e.blockedHosts.insert(host)
                    e.lock.withLock { e._bypassed += 1 }
                }
            }
            trial = nil; other = nil
            return true
        }

        private func tell(_ end: Journal.End) {
            if !told { e.journal.add(place, end) }
            told = true
        }

        private func send(_ flags: Int, _ seq: UInt32, _ window: Int, options: Bytes = [], payload: ArraySlice<UInt8> = []) {
            e.out.append(Packets.tcp(key.dst, key.dport, app, key.sport, seq: seq, ack: rcvNxt, flags: flags,
                                     window: window, options: options, payload: payload))
        }

        private func synAck() {
            let m = Engine.mtu - 40
            var o: Bytes = [2, 4, UInt8(m >> 8), UInt8(m & 255)]
            if scale >= 0 { o += [1, 3, 3, UInt8(Engine.windowScale)] }
            advertised = 65535
            send(Packets.syn | Packets.ack, iss, 65535, options: o)
            sndNxt = iss &+ 1
        }

        func receive(_ seq: UInt32, _ ack: UInt32, _ flags: Int, _ window: Int, _ p: Bytes, _ from: Int) {
            if flags & Packets.rst != 0 { return shut() }
            if !open { return }                        // still connecting: the app repeats its SYN
            if flags & Packets.syn != 0 { return synAck() }
            let len = p.count - from
            if flags & Packets.ack != 0 { acked(ack, window, len > 0 || flags & Packets.fin != 0) }
            if gone { return }
            if len > 0 {
                ackDue = true
                let skip = Int(Int32(bitPattern: rcvNxt &- seq))      // >0: partly or fully repeated
                if skip >= 0, skip < len, !appFin {
                    let fresh = min(len - skip, Engine.receiveBuffer - held)
                    if fresh > 0 {
                        rcvNxt = rcvNxt &+ UInt32(fresh)
                        accept(p[(from + skip)..<(from + skip + fresh)])
                    }
                }
            }
            if flags & Packets.fin != 0 {
                ackDue = true
                if !appFin, seq &+ UInt32(len) == rcvNxt {
                    appFin = true
                    rcvNxt = rcvNxt &+ 1
                    releaseHello("none")
                }
            }
            push()
        }

        private func acked(_ ack: UInt32, _ window: Int, _ carriesData: Bool) {
            let n = Int(Int32(bitPattern: ack &- sndUna))
            guard n >= 0, n <= outstanding else { return }
            let scaled = scale >= 0 ? window << min(scale, 14) : window
            if n > 0 {
                drop(min(n - (sndUna == iss ? 1 : 0), downCount))
                sndUna = ack
                progress = Sockets.now(); rto = Engine.rtoMin; dupAcks = 0
            } else if !carriesData, outstanding > 0, scaled == appWindow {
                dupAcks += 1
                if dupAcks == 3 { rewind() }
            }
            appWindow = scaled
            if finSent, ack == sndNxt, appFin { shut() }
        }

        private func drop(_ n: Int) {
            downAt += n
            e.buffered -= n
            if downAt == down.count { down = []; downAt = 0 }
            else if downAt > 32 * 1024 { down.removeFirst(downAt); downAt = 0 }
        }

        private func rewind() {
            if sndUna == iss { return }
            sndNxt = sndUna
            finSent = false
            progress = Sockets.now()
        }

        private func accept(_ data: ArraySlice<UInt8>) {
            guard hello != nil else {
                trial? += data
                return enqueue(Desync.Chunk(data: Bytes(data)))
            }
            if hello!.isEmpty { helloSince = Sockets.now() }
            hello! += data
            // A ClientHello often spans packets; where to cut is only known once it is whole.
            let need = Desync.recordLength(hello!)
            if need == -1 || (need > 0 && hello!.count >= need) || hello!.count > Engine.receiveBuffer / 2 {
                releaseHello(e.isLocal(key.dst) ? "none" : e.technique)
            }
        }

        private func releaseHello(_ wanted: String) {
            guard let first = hello else { return }
            hello = nil
            if first.isEmpty { return }
            let name = Desync.sni(first)
            if let name { place = name }
            tls = Desync.recordLength(first) > 0
            let technique = Options.covers(e.sites, name) ? wanted : "none"
            attempt = technique
            if technique != "none", Desync.recordLength(first) > 0 {
                host = name ?? String(key.dst)
                if e.blockedHosts.contains(host) { other = "none" } else { attempt = "none"; other = technique }
                trial = first
                helloSize = first.count
                asked = Sockets.now()
            }
            Desync.plan(first, attempt).forEach(enqueue)
        }

        private func enqueue(_ c: Desync.Chunk) {
            up.append(c)
            upBytes += c.data.count
            if up.count == 1, c.delay > 0 { hold = Sockets.now() + c.delay }
        }

        /// Write queued bytes to the server.
        private func push() {
            if gone || !linked { return }
            blocked = false
            while let c = up.first, hold == .infinity {
                if c.ttl > 0 { Sockets.setTTL(fd, c.ttl) }
                let n = c.urgent ? Sockets.sendUrgent(fd, c.data)
                    : c.data.withUnsafeBytes { Darwin.send(fd, $0.baseAddress! + upAt, c.data.count - upAt, 0) }
                if c.ttl > 0 { Sockets.setTTL(fd, 64) }
                if n < 0 {
                    if errno == EAGAIN || errno == EINTR { blocked = true; break }
                    return broken()
                }
                upAt += n; upBytes -= n
                if upAt < c.data.count { blocked = true; break }
                up.removeFirst(); upAt = 0
                if let next = up.first, next.delay > 0 { hold = Sockets.now() + next.delay }
            }
            if up.isEmpty, appFin, !upShut { upShut = true; shutdown(fd, SHUT_WR) }
            // The app may be waiting for room that an earlier, small window denied it.
            if advertised < mss, Engine.receiveBuffer - held >= Engine.receiveBuffer / 2 { ackDue = true }
        }

        /// Read from the server while the app has room to take it.
        private func pull() {
            let room = min(e.io.count, Engine.sendBuffer - downCount)
            if room <= 0 || serverEof || e.buffered >= Engine.totalBuffer { return }
            let n = recv(fd, &e.io, room, 0)
            if n == 0 { if !retry() { serverEof = true; if hello == nil { tell(.fail) } } }
            else if n > 0 {
                if trial != nil, !answered(e.io[0]), retry() { return }
                if !told { tell(!tls ? .pass : e.io[0] != 0x16 ? .fail : attempt == "none" ? .pass : .bypass) }
                down += e.io[..<n]; e.buffered += n
            }
            else if errno != EAGAIN && errno != EINTR { broken() }
        }

        /// Send the app whatever is due: data its window allows, a FIN, or a bare ACK.
        func flush() {
            if gone || !open { return }
            if sndUna != iss {
                while !finSent {
                    let sent = outstanding, n = min(mss, downCount - sent, appWindow - sent)
                    if n <= 0 { break }
                    if sent == 0 { progress = Sockets.now() }
                    let a = downAt + sent
                    segment(sent + n == downCount ? Packets.psh | Packets.ack : Packets.ack, down[a..<(a + n)])
                    sndNxt = sndNxt &+ UInt32(n)
                }
                if serverEof, !finSent, outstanding == downCount {
                    if outstanding == 0 { progress = Sockets.now() }
                    segment(Packets.fin | Packets.ack, [])
                    sndNxt = sndNxt &+ 1
                    finSent = true
                }
            }
            if ackDue { segment(Packets.ack, []) }
        }

        private func segment(_ flags: Int, _ payload: ArraySlice<UInt8>) {
            ackDue = false
            let room = max(0, Engine.receiveBuffer - held)
            let window = min(65535, scale >= 0 ? room >> Engine.windowScale : room)
            advertised = scale >= 0 ? window << Engine.windowScale : window
            send(flags, sndNxt, window, payload: payload)
        }

        func tick(_ now: Double) {
            if gone { return }
            if !linked { if now - dialled >= Engine.connectTimeout { abort() }; return }
            if other != nil, now - asked >= Engine.answerWait, retry() { return }
            if hold <= now { hold = .infinity; push() }
            if gone { return }
            if hello?.isEmpty == false, now - helloSince >= Engine.helloWait { releaseHello("none"); push() }
            if !gone, outstanding > 0, now - progress >= rto {
                if rto > Engine.giveUp { return abort() }
                rto *= 2
                if sndUna == iss { synAck(); progress = now } else { rewind() }
            }
        }

        /// `told`: cut by us, which says nothing about the site.
        func abort(told: Bool = false) {
            if gone { return }
            if !told, !linked || hello == nil { tell(.fail) }
            send(Packets.rst | Packets.ack, open ? sndNxt : 0, 0)
            shut()
        }

        func shut() {
            if gone { return }
            gone = true
            e.buffered -= downCount
            down = []; downAt = 0
            if e.tcp[key] === self { e.tcp[key] = nil }
            close(fd)
        }
    }
}
