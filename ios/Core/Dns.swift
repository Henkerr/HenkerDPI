import Foundation

/// Answers DNS over HTTPS, with plain DNS as the last resort.
final class Dns: @unchecked Sendable {
    // By address: a line that forges DNS cannot be trusted to find them by name.
    static let servers = Options.resolvers
    private var preferred: String?
    /// The chosen one goes first; the others still step in when it does not answer.
    var order: [String] {
        let first = lock.withLock { preferred }
        return Self.servers.filter { $0 == first } + Self.servers.filter { $0 != first }
    }
    func prefer(_ server: String?) {
        if lock.withLock({ defer { preferred = server }; return preferred != server }) { forget() }
    }
    /// The network's own resolvers, the only ones that know its local names.
    var systemServers: [String] = []

    private struct Cached { let answer: Bytes, records: [Int], at: Double, ttl: UInt32 }
    private struct Name: Hashable { let name: String, type: Int }
    private var cache: [Name: Cached] = [:]
    private let lock = NSLock()

    private let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 4
        c.connectionProxyDictionary = [:]
        c.urlCache = nil
        return URLSession(configuration: c)
    }()

    /// Raw DNS query in, raw answer out. Nil when nothing could answer.
    func answer(_ query: Bytes) async -> Bytes? {
        guard let (name, type) = Self.question(query) else { return nil }
        // The tunnel is IPv4 only, and an HTTPS record would advertise the QUIC that
        // the engine refuses. "No such record" makes apps use A at once.
        if type == 28 || type == 65 { return Self.empty(query) }
        if Self.isLocal(name), let r = await plain(query, systemServers) { return r }
        // Every request saved is a radio that stays asleep and a page that opens sooner.
        if let r = cached(query, name, type) { return r }
        let order = self.order
        for server in order {
            var r = URLRequest(url: URL(string: "https://\(server)/dns-query")!)
            r.httpMethod = "POST"
            r.httpBody = Data(query)
            r.setValue("application/dns-message", forHTTPHeaderField: "Content-Type")
            r.setValue("application/dns-message", forHTTPHeaderField: "Accept")
            if let (d, resp) = try? await session.data(for: r),
               (resp as? HTTPURLResponse)?.statusCode == 200, d.count >= 12 {
                var b = Bytes(d)
                b[0] = query[0]; b[1] = query[1]
                store(b, name, type)
                return b
            }
        }
        return await plain(query, systemServers + order)
    }

    /// Answers can differ between networks, so a new one starts empty.
    func forget() { lock.withLock { cache.removeAll() } }

    func store(_ answer: Bytes, _ name: String, _ type: Int, now: Double = Sockets.now()) {
        // About another name: never file it under this one.
        guard let (about, kind) = Self.question(answer), about == name, kind == type else { return }
        let records = Self.records(answer)
        guard let ttl = records.map({ Packets.u32(answer, $0 + 4) }).min(), ttl > 0, ttl < 1 << 31,
              records.count == Packets.u16(answer, 6), answer[3] & 15 == 0 else { return }
        lock.withLock {
            if cache.count >= 512 { cache.removeAll() }
            cache[Name(name: name, type: type)] = Cached(answer: answer, records: records, at: now, ttl: ttl)
        }
    }

    /// The stored answer as the resolver would give it now: same question, less time to live.
    func cached(_ query: Bytes, _ name: String, _ type: Int, now: Double = Sockets.now()) -> Bytes? {
        guard let c = lock.withLock({ cache[Name(name: name, type: type)] }), now - c.at < Double(c.ttl),
              let end = Self.nameEnd(query, 12) else { return nil }
        var r = c.answer
        r[0] = query[0]; r[1] = query[1]
        r.replaceSubrange(12..<end, with: query[12..<end])     // some clients vary the case and check it
        for o in c.records { Packets.p32(&r, o + 4, Packets.u32(r, o + 4) - UInt32(max(0, now - c.at))) }
        return r
    }

    func resolve(_ host: String) async -> UInt32? {
        guard let r = await answer(Self.query(host)) else { return nil }
        return Self.addresses(r).first
    }

    private func plain(_ query: Bytes, _ servers: [String]) async -> Bytes? {
        await withCheckedContinuation { done in
            DispatchQueue.global().async {
                for s in servers where s.split(separator: ".").count == 4 {
                    guard let (fd, addr) = Sockets.open(Packets.ip(s), 53, type: SOCK_DGRAM) else { continue }
                    defer { close(fd) }
                    guard Sockets.with(addr, { connect(fd, $0, $1) }) == 0,
                          send(fd, query, query.count, 0) == query.count else { continue }
                    var p = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
                    guard poll(&p, 1, 2000) == 1 else { continue }
                    var b = Bytes(repeating: 0, count: 4096)
                    let n = recv(fd, &b, b.count, 0)
                    if n >= 12 { return done.resume(returning: Bytes(b[..<n])) }
                }
                done.resume(returning: nil)
            }
        }
    }

    static func isLocal(_ name: String) -> Bool {
        !name.contains(".") || [".local", ".lan", ".home", ".internal", ".home.arpa"].contains { name.hasSuffix($0) }
    }

    static func query(_ host: String) -> Bytes {
        var q: Bytes = [0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0]
        for l in host.split(separator: ".") { q.append(UInt8(l.utf8.count)); q += l.utf8 }
        return q + [0, 0, 1, 0, 1]
    }

    private static func nameEnd(_ b: Bytes, _ from: Int) -> Int? {
        var o = from
        while o < b.count {
            if b[o] == 0 { return o + 1 }
            if b[o] >= 0xc0 { return o + 2 }
            o += Int(b[o]) + 1
        }
        return nil
    }

    /// (lower-case name, type) of the first question.
    static func question(_ q: Bytes) -> (String, Int)? {
        guard let end = nameEnd(q, 12), end + 4 <= q.count else { return nil }
        var labels: [String] = [], o = 12
        while q[o] != 0, q[o] < 0xc0 {
            labels.append(String(decoding: q[(o + 1)...(o + Int(q[o]))], as: UTF8.self))
            o += Int(q[o]) + 1
        }
        return (labels.joined(separator: ".").lowercased(), Packets.u16(q, end))
    }

    static func empty(_ q: Bytes) -> Bytes {
        var r = Bytes(q[..<(nameEnd(q, 12)! + 4)])
        Packets.p16(&r, 2, 0x8180); Packets.p16(&r, 4, 1)
        for o in [6, 8, 10] { Packets.p16(&r, o, 0) }
        return r
    }

    /// Where the fixed part (type, class, TTL, length) of each answer record starts.
    private static func records(_ r: Bytes) -> [Int] {
        guard r.count >= 12, var o = nameEnd(r, 12) else { return [] }
        o += 4
        var out: [Int] = []
        for _ in 0..<Packets.u16(r, 6) {
            guard let e = nameEnd(r, o), e + 10 <= r.count else { break }
            o = e + 10 + Packets.u16(r, e + 8)
            guard o <= r.count else { break }
            out.append(e)
        }
        return out
    }

    static func addresses(_ r: Bytes) -> [UInt32] {
        records(r).filter { Packets.u16(r, $0) == 1 && Packets.u16(r, $0 + 8) == 4 }.map { Packets.u32(r, $0 + 10) }
    }
}
