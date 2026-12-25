// Input nobody promised to keep well-formed, and servers that refuse the handshake.
// Everything stays on this machine.
import Foundation

private struct Random: RandomNumberGenerator {          // seeded, so a failure can be repeated
    var s: UInt64
    mutating func next() -> UInt64 {
        s &+= 0x9e37_79b9_7f4a_7c15
        var z = s
        z = (z ^ (z >> 30)) &* 0xbf58_476d_1ce4_e5b9
        z = (z ^ (z >> 27)) &* 0x94d0_49bb_1331_11eb
        return z ^ (z >> 31)
    }
}

private func mutate(_ seeds: [Bytes], _ r: inout Random) -> Bytes {
    var b = seeds.randomElement(using: &r)!
    let n = Int.random(in: 0...(b.count + 8), using: &r)
    b = n <= b.count ? Bytes(b[..<n]) : b + Bytes(repeating: 0, count: n - b.count)
    for _ in 0..<Int.random(in: 0..<6, using: &r) where !b.isEmpty {
        b[Int.random(in: 0..<b.count, using: &r)] = UInt8.random(in: 0...255, using: &r)
    }
    return b
}

/// Any app on the phone can send these. Swift stops the process on a bad index, so
/// reaching the end is the check.
func hostileInput() {
    var r = Random(s: 1)
    let dns = Dns()
    var answer = Dns.empty(Dns.query("discord.com"))
    Packets.p16(&answer, 6, 1)
    answer += [0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4]
    dns.store(answer, "bank.example", 1)
    precondition(dns.cached(Dns.query("bank.example"), "bank.example", 1) == nil, "stored under another name")

    let seeds = [Dns.query("discord.com"), answer, hello("discord.com"), []]
    func feed(_ b: Bytes) {
        if let (name, type) = Dns.question(b) {
            _ = Dns.empty(b)
            _ = dns.cached(b, name, type)
            dns.store(b, name, type)
            _ = dns.cached(Dns.query(name), name, type)
        }
        _ = Dns.addresses(b); _ = Desync.sni(b); _ = Desync.recordLength(b)
        for t in Desync.techniques { _ = Desync.plan(b, t) }
        if b.count >= 20 { _ = Desync.opensCall(b, 0, b.count) }
    }
    for s in seeds { for n in 0...s.count { feed(Bytes(s[..<n])) } }
    for _ in 0..<100_000 { feed(mutate(seeds, &r)) }

    // Whole packets, always addressed to a closed port of this machine.
    let app = Packets.ip("198.18.0.2"), me = Packets.ip("127.0.0.1")
    let engine = Engine(dns: dns, isLocal: { _ in false }) { _ in }
    engine.start()
    let packets = [
        Packets.tcp(app, 4000, me, 1, seq: 1, ack: 0, flags: Packets.syn, window: 1000, options: [2, 4, 5, 180, 1, 3, 3, 7]),
        Packets.tcp(app, 4000, me, 1, seq: 2, ack: 1, flags: Packets.ack, window: 1000, payload: hello("discord.com")[...]),
        Packets.udp(app, 4000, me, 1, ([0, 1, 0, 70] + Bytes(repeating: 0, count: 70))[...]),
    ]
    for _ in 0..<400 {
        engine.input((0..<50).map { _ in
            var p = mutate(packets, &r)
            if p.count >= 20 { Packets.p32(&p, 16, me) }
            let h = p.isEmpty ? 0 : Int(p[0] & 15) * 4
            if p.count >= h + 4 { Packets.p16(&p, h + 2, 1) }
            if h < 20, p.count >= 20 { Packets.p32(&p, 16, me) }
            return p
        })
        usleep(500)
    }
    engine.stop()
    print("hostile input ok")
}

/// A server on this machine that also plays the line in front of it.
private final class Server: @unchecked Sendable {
    enum Line { case open, resetsName, dropsName }
    enum Taste { case any, alert, eof, reset }         // what it does to a reshaped ClientHello
    var line = Line.open, taste = Taste.any
    var hold = false                                   // keep the connection until the other side ends it
    private var _cut = false
    var cut: Bool { lock.withLock { _cut } }
    private(set) var port = 0
    private var fd: Int32 = -1
    private let lock = NSLock()
    private var _seen: [(whole: Bool, bytes: Bytes)] = []
    /// Each connection: whether the name could be read in one piece, and all bytes received.
    var seen: [(whole: Bool, bytes: Bytes)] { lock.withLock { _seen } }
    func reset() { lock.withLock { _seen = [] } }

    init() {
        fd = socket(AF_INET, SOCK_STREAM, 0)
        let (_, addr) = Sockets.address(Packets.ip("127.0.0.1"), 0)!
        precondition(Sockets.with(addr, { bind(fd, $0, $1) }) == 0 && listen(fd, 64) == 0)
        var a = sockaddr_in(), n = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &n) } }
        port = Int(UInt16(bigEndian: a.sin_port))
        Thread.detachNewThread { [self] in
            while case let c = accept(fd, nil, nil), c >= 0 { Thread.detachNewThread { self.serve(c) } }
        }
    }

    private func serve(_ c: Int32) {
        Sockets.set(c, SOL_SOCKET, SO_NOSIGPIPE, 1)
        var all = Bytes(), first = Bytes(), buf = Bytes(repeating: 0, count: 65536)
        var p = pollfd(fd: c, events: Int16(POLLIN), revents: 0)
        while poll(&p, 1, all.isEmpty ? 5000 : 150) == 1 {
            let n = recv(c, &buf, buf.count, 0)
            if n <= 0 { break }
            all += buf[..<n]
            if first.isEmpty { first = all }
        }
        let name = Data("blocked.example".utf8)
        let whole = Data(first).range(of: name) != nil
        let reshaped = first.count != all.count || Desync.recordLength(all) != all.count
        lock.withLock { _seen.append((whole, all)) }
        func cut() { var l = linger(l_onoff: 1, l_linger: 0); setsockopt(c, SOL_SOCKET, SO_LINGER, &l, socklen_t(MemoryLayout<linger>.size)) }
        if whole, line == .resetsName { cut(); close(c); return }
        if whole, line == .dropsName { sleep(8); close(c); return }
        if reshaped {
            switch taste {
            case .any: break
            case .alert: send(c, [0x15, 3, 3, 0, 2, 2, 47], 7, 0); close(c); return
            case .eof: close(c); return
            case .reset: cut(); close(c); return
            }
        }
        send(c, [0x16, 3, 3, 0, 1, 2], 6, 0)
        if hold { _ = recv(c, &buf, 1, 0); lock.withLock { _cut = true } } else { usleep(200_000) }
        close(c)
    }
}

/// Just enough of an app's TCP to open a connection, send a ClientHello and read the first reply.
private final class App: @unchecked Sendable {
    private let ip = Packets.ip("198.18.0.2"), me = Packets.ip("127.0.0.1")
    private let arrived = NSCondition()
    private var inbox: [Bytes] = [], nextPort = 20000
    var engine: Engine!

    init() { engine = Engine(dns: Dns(), isLocal: { _ in false }) { [self] p in arrived.withLock { inbox += p; arrived.broadcast() } } }

    private func wait(_ port: Int, _ limit: Double, _ ok: (Bytes) -> Bool) -> Bytes? {
        let end = Date(timeIntervalSinceNow: limit)
        arrived.lock(); defer { arrived.unlock() }
        while true {
            if let i = inbox.firstIndex(where: { Packets.u16($0, 22) == port && ok($0) }) { return inbox.remove(at: i) }
            if !arrived.wait(until: end) { return nil }
        }
    }

    /// Whether the app was told that its latest connection is over.
    func wasCut() -> Bool { wait(nextPort, 2) { $0[33] & 0x04 != 0 } != nil }

    /// The first bytes the app gets back; empty when the connection was reset or closed.
    func ask(_ port: Int, _ bytes: Bytes) -> Bytes {
        nextPort += 1
        let sport = nextPort
        engine.input([Packets.tcp(ip, sport, me, port, seq: 100, ack: 0, flags: Packets.syn, window: 65535)])
        guard let s = wait(sport, 5, { $0[33] & 0x12 == 0x12 }) else { return [] }
        engine.input([Packets.tcp(ip, sport, me, port, seq: 101, ack: Packets.u32(s, 24) &+ 1,
                                  flags: Packets.ack | Packets.psh, window: 65535, payload: bytes[...])])
        guard let d = wait(sport, 9, { $0.count > 40 || $0[33] & 0x05 != 0 }) else { return [] }
        return Bytes(d[40...])
    }
}

/// A blocked site opens, a site that refuses reshaping is left alone, and the app's own
/// handshake always arrives byte for byte: the engine must never be able to weaken it.
func serversThatRefuse() {
    let server = Server(), app = App(), h = hello("blocked.example")
    app.engine.start()
    func logged(_ what: String, _ end: Journal.End) {
        let l = app.engine.journal.all.first
        precondition(l?.end == end && l?.host == "blocked.example", "\(what): the log says \(String(describing: l))")
    }
    func open(_ what: String, tries: Int) {
        server.reset()
        precondition(app.ask(server.port, h).first == 0x16, "\(what): no ServerHello")
        precondition(server.seen.count == tries, "\(what): \(server.seen.count) connections")
        for c in server.seen { precondition(payload(c.bytes) == payload(h), "\(what): handshake changed") }
    }
    for t in Desync.techniques where t != "none" {
        app.engine.networkChanged(); usleep(50_000)
        app.engine.technique = t
        server.line = .open; server.taste = .alert
        open("\(t): site nobody blocks", tries: 1)
        precondition(server.seen[0].bytes == h, "\(t): reshaped without need")
        logged("\(t): not blocked", .pass)
        server.line = .resetsName; server.taste = .any
        open("\(t): blocked by reset", tries: 2)
        logged("\(t): blocked", .bypass)
        open("\(t): remembered", tries: 1)
        server.line = .open
        for taste in [Server.Taste.alert, .eof, .reset] where t.hasPrefix("tlsrec") {
            app.engine.networkChanged(); usleep(50_000)
            server.line = .resetsName; server.taste = .any
            open("\(t): blocked again", tries: 2)
            server.line = .open; server.taste = taste
            open("\(t): now refuses with \(taste)", tries: 2)
            open("\(t): left alone after \(taste)", tries: 1)
        }
    }
    app.engine.networkChanged(); usleep(50_000)
    app.engine.technique = "tlsrec"
    server.line = .dropsName; server.taste = .any
    open("blocked by silence", tries: 2)
    // A site that was not chosen goes out as the app wrote it, and stays blocked.
    app.engine.networkChanged(); usleep(50_000)
    server.line = .resetsName
    app.engine.sites = ["other.example"]; server.reset()
    precondition(app.ask(server.port, h).isEmpty && server.seen.count == 1 && server.seen[0].bytes == h, "touched a site not chosen")
    logged("blocked and not chosen", .fail)
    app.engine.sites = ["example"]
    open("chosen", tries: 2)
    app.engine.sites = nil
    // Off means off: a connection opened while on must not outlive it.
    server.line = .open; server.hold = true
    open("still open", tries: 1)
    precondition(!server.cut)
    app.engine.stop()
    precondition(app.wasCut(), "the app was not told")
    logged("switched off", .bypass)                    // our own cut is not the site's failure
    usleep(100_000)
    precondition(server.cut, "the site is still connected")
    print("servers that refuse ok, off cuts what was open")
}
