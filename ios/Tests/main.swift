// Checks for the iOS core that run on a Mac, where no phone or tunnel is needed.
//   swiftc -O ios/Core/*.swift ios/Tests/*.swift -o /tmp/core && /tmp/core
// "offline" leaves out the checks that need the internet.
// With "serve <port>" it becomes the far end of ios/Tests/client.py: a Linux
// container whose real TCP stack talks to this engine as an iPhone's would.
import Foundation

func hello(_ host: String) -> Bytes {
    func p16(_ v: Int) -> Bytes { [UInt8(v >> 8), UInt8(v & 255)] }
    let h = Bytes(host.utf8)
    // Step by step: written as one sum each, the compiler gives up on the types.
    var ext: Bytes = p16(0)
    ext += p16(h.count + 5)
    ext += p16(h.count + 3)
    ext.append(0)
    ext += p16(h.count)
    ext += h
    var body: Bytes = [3, 3]
    body += Bytes(repeating: 0, count: 32)
    body.append(0)
    body += p16(2)
    body += [0x13, 1, 1, 0] as Bytes
    body += p16(ext.count)
    body += ext
    var hs: Bytes = [1, 0]
    hs += p16(body.count)
    hs += body
    var record: Bytes = [0x16, 3, 1]
    record += p16(hs.count)
    record += hs
    return record
}

/// The handshake bytes inside consecutive TLS records.
func payload(_ b: Bytes) -> Bytes {
    var out = Bytes(), o = 0
    while o < b.count {
        precondition(b[o] == 0x16)
        let n = Packets.u16(b, o + 3)
        out += b[(o + 5)..<(o + 5 + n)]; o += 5 + n
    }
    return out
}

func unitTests() {
    let h = hello("discord.com")
    precondition(Desync.sni(h) == "discord.com")
    precondition(Desync.sni(Bytes("GET / HTTP/1.1\r\n".utf8)) == nil)
    for n in 0..<h.count { precondition(Desync.sni(Bytes(h[..<n])) == nil) }
    let http = Bytes("GET / HTTP/1.1\r\nHost: discord.com\r\n\r\n".utf8)
    for t in Desync.techniques {
        let sent = Desync.plan(h, t).flatMap(\.data)
        precondition(payload(sent) == payload(h), t)
        precondition(Desync.plan(http, t).flatMap(\.data) == http, t)
        if t.hasPrefix("tlsrec") { precondition(Data(sent).range(of: Data("discord.com".utf8)) == nil) }
    }
    let discovery: Bytes = [0, 1, 0, 70] + Bytes(repeating: 0, count: 70)
    let stun: Bytes = [0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42] + Bytes(repeating: 7, count: 12)
    precondition(Desync.opensCall(discovery, 0, 74) && Desync.opensCall([9, 9] + stun, 2, 20))
    precondition(!Desync.opensCall(discovery, 0, 73) && !Desync.opensCall(Bytes(repeating: 0, count: 74), 0, 74))
    precondition(Desync.plan(h, "oob").map(\.urgent) == [true, false])
    let a = Packets.ip("198.18.0.2"), b = Packets.ip("1.1.1.1")
    for n in [0, 1, 7, 1400] {
        let d = (0..<n).map { UInt8(truncatingIfNeeded: $0 * 7) }
        let t = Packets.tcp(a, 4000, b, 443, seq: .max, ack: 9, flags: Packets.ack, window: 1000, payload: d[...])
        precondition(Packets.checksum(t, 0, 20) == 0 && Packets.l4Checksum(t, 20, t.count, Packets.tcp) == 0)
        let u = Packets.udp(a, 4000, b, 53, d[...])
        precondition(Packets.l4Checksum(u, 20, u.count, Packets.udp) == 0)
        let i = Packets.unreachable(u)
        precondition(Packets.checksum(i, 20, i.count) == 0)
    }
    var q = Dns.query("discord.com"); q[1] = 42
    precondition(Dns.question(q)! == ("discord.com", 1))
    var r = Dns.empty(q)
    precondition(r.count == q.count && r[1] == 42 && Dns.addresses(r).isEmpty)
    Packets.p16(&r, 6, 1)
    r += [0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 162, 159, 1, 2]
    precondition(Dns.addresses(r) == [Packets.ip("162.159.1.2")])
    let dns = Dns()
    dns.store(r, "discord.com", 1, now: 0)
    var again = Dns.query("DISCORD.com"); again[1] = 7
    let hit = dns.cached(again, "discord.com", 1, now: 20)!
    precondition(hit[1] == 7 && hit[12..<again.count] == again[12...] && Packets.u32(hit, hit.count - 10) == 40)
    precondition(Dns.addresses(hit) == Dns.addresses(r))
    precondition(dns.cached(again, "discord.com", 1, now: 60) == nil && dns.cached(again, "discord.com", 16, now: 0) == nil)
    dns.forget()
    precondition(dns.cached(again, "discord.com", 1, now: 0) == nil)
    precondition(Dns.isLocal("nas.local") && Dns.isLocal("router") && !Dns.isLocal("x.com"))
    precondition(Routes.isLocal(Packets.ip("192.168.1.1")) && !Routes.isLocal(Packets.ip("198.18.0.1")))
    precondition(Options.techniques == Desync.techniques.filter { $0 != "none" })
    let some: Set = ["discord.com", "bbc.co.uk"]
    for h in ["discord.com", "GATEWAY.discord.com", "www.bbc.co.uk"] { precondition(Options.covers(some, h), h) }
    for h in ["notdiscord.com", "com", "co.uk", "", "discord.com.evil.example", nil] { precondition(!Options.covers(some, h), h ?? "nil") }
    precondition(Options.covers(nil, nil) && !Options.covers([], "discord.com"))
    precondition(Options.names(" https://www.Roblox.com/home?x=1, wattpad.com;\nroblox.com  a.b:443 localhost . ") == ["roblox.com", "wattpad.com", "a.b"])
    let o = Options(technique: "oob", resolver: "9.9.9.9", sites: some)
    precondition(try! JSONDecoder().decode(Options.self, from: JSONEncoder().encode(o)) == o)
    dns.prefer("9.9.9.9"); precondition(dns.order == ["9.9.9.9", "1.1.1.1", "8.8.8.8"])
    dns.prefer("6.6.6.6"); precondition(dns.order == Dns.servers)      // never one we do not know
    let j = Journal()
    for (h, e) in [("a.example", Journal.End.pass), ("a.example", .pass), ("a.example", .bypass), ("a.example", .pass)] { j.add(h, e) }
    precondition(j.all.map { "\($0.end) \($0.n)" } == ["pass 1", "bypass 1", "pass 2"])
    precondition(try! JSONDecoder().decode([Journal.Line].self, from: JSONEncoder().encode(j.all)) == j.all)
    for i in 0..<1000 { j.add("\(i).example", .fail) }
    precondition(j.all.count == 300 && j.all[0].host == "999.example" && Set(j.all.map(\.id)).count == 300)
    j.clear(); precondition(j.all.isEmpty)
    print("unit tests ok")
}

/// Packets over one TCP connection, each with a two-byte length in front.
func serve(_ port: Int) {
    let s = socket(AF_INET, SOCK_STREAM, 0)
    Sockets.set(s, SOL_SOCKET, SO_REUSEADDR, 1)
    let (_, addr) = Sockets.address(Packets.ip("127.0.0.1"), port)!
    precondition(Sockets.with(addr, { bind(s, $0, $1) }) == 0 && listen(s, 1) == 0)
    print("listening"); fflush(stdout)
    let c = accept(s, nil, nil)
    Sockets.set(c, IPPROTO_TCP, TCP_NODELAY, 1)
    Sockets.set(c, SOL_SOCKET, SO_NOSIGPIPE, 1)
    let engine = Engine(dns: Dns()) { packets in
        var b = Bytes()
        for p in packets { b += [UInt8(p.count >> 8), UInt8(p.count & 255)] + p }
        var o = 0
        while o < b.count {
            let n = b.withUnsafeBytes { send(c, $0.baseAddress! + o, b.count - o, 0) }
            if n <= 0 { return }
            o += n
        }
    }
    engine.start()
    var buf = Bytes(), chunk = Bytes(repeating: 0, count: 256 * 1024)
    while true {
        let n = recv(c, &chunk, chunk.count, 0)
        if n <= 0 { break }
        buf += chunk[..<n]
        var o = 0, packets: [Bytes] = []
        while o + 2 <= buf.count {
            let len = Packets.u16(buf, o)
            if o + 2 + len > buf.count { break }
            packets.append(Bytes(buf[(o + 2)..<(o + 2 + len)])); o += 2 + len
        }
        buf.removeFirst(o)
        engine.input(packets)
    }
    engine.stop()
    var u = rusage(); getrusage(RUSAGE_SELF, &u)
    let cpu = Double(u.ru_utime.tv_sec + u.ru_stime.tv_sec) + Double(u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e6
    let ends = Dictionary(grouping: engine.journal.all, by: \.end).map { "\($0) \($1.map(\.n).reduce(0, +))" }.sorted()
    print("log:", ends.joined(separator: ", "))
    print("reshaped \(engine.bypassed) handshakes, peak memory \(u.ru_maxrss / 1_048_576) MB, cpu \(cpu) s")
}

/// iOS ends a tunnel at 50 MB, so what the system's packet call leaves behind has to go while
/// the engine runs; and packets still arrive while it is being stopped.
func packetsAreFreedAndStopIsSafe() {
    final class Kept: NSObject {
        nonisolated(unsafe) static var alive = 0
        static let lock = NSLock()
        override init() { super.init(); Self.lock.withLock { Self.alive += 1 } }
        deinit { Self.lock.withLock { Self.alive -= 1 } }
    }
    let quic = Packets.udp(1, 1, 2, 443, [1, 2, 3]), answered = DispatchSemaphore(value: 0)
    let engine = Engine(dns: Dns()) { _ in
        _ = Unmanaged.passRetained(Kept()).autorelease()
        answered.signal()
    }
    engine.start()
    for _ in 0..<200 { engine.input([quic]); answered.wait() }
    usleep(100_000)
    let left = Kept.lock.withLock { Kept.alive }
    precondition(left == 0, "\(left) of 200 still in memory")
    engine.stop()

    let lock = NSLock(), over = DispatchGroup()
    var current: Engine?, going = true
    for _ in 0..<4 {
        DispatchQueue.global().async(group: over) {
            while lock.withLock({ going }) { lock.withLock { current }?.input([quic]) }
        }
    }
    for _ in 0..<1000 {
        let e = Engine(dns: Dns()) { _ in }
        lock.withLock { current = e }
        e.start(); usleep(200); e.stop()
    }
    lock.withLock { going = false }
    over.wait()
    print("packets freed, stop under traffic ok")
}

if CommandLine.arguments.count == 3, CommandLine.arguments[1] == "serve" {
    serve(Int(CommandLine.arguments[2])!)
} else {
    unitTests()
    hostileInput()
    serversThatRefuse()
    packetsAreFreedAndStopIsSafe()
    if CommandLine.arguments.contains("offline") { exit(0) }
    let done = DispatchSemaphore(value: 0)
    Task {
        let tuner = Tuner(dns: Dns(), cancelled: { false })
        for h in ["expired", "wrong.host", "self-signed", "untrusted-root"] {
            let accepted = await tuner.handshake(h + ".badssl.com", "none")
            precondition(!accepted, "accepted the certificate of \(h)")
        }
        let control = await tuner.handshake("sha256.badssl.com", "none")
        print(control ? "bad certificates refused" : "NOT TESTED: badssl.com is unreachable")
        print("technique for this line:", await tuner.choose())
        done.signal()
    }
    done.wait()
}
