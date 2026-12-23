import Foundation
import Security

/// Finds the technique this line needs, like macos/autotune_mac.py: one that opens
/// a blocked site without breaking sites that were never blocked.
struct Tuner {
    static let probes = ["discord.com", "gateway.discord.gg", "x.com", "www.instagram.com"]
    static let controls = ["www.google.com", "www.cloudflare.com"]
    private static let timeout = 5.0, budget = 90.0

    let dns: Dns
    let cancelled: @Sendable () -> Bool

    /// The technique, and whether the result is worth remembering for this network.
    func choose() async -> (String, Bool) {
        let end = Sockets.now() + Self.budget
        func late() -> Bool { cancelled() || Sockets.now() > end }
        let fallback = Desync.techniques[0]

        var online = false
        for c in Self.controls where !online { online = await handshake(c, "none") }
        if !online { return (fallback, false) }
        var target: String?
        for p in Self.probes where target == nil && !late() {
            if !(await works(p, "none")) { target = p }
        }
        search: for t in Desync.techniques {
            if late() { break }
            if let target, !(await works(target, t)) { continue }
            for c in Self.controls where !(await works(c, t)) { continue search }
            return (t, true)
        }
        return (fallback, false)
    }

    // One reset can be coincidence, two in a row are the line.
    private func works(_ host: String, _ technique: String) async -> Bool {
        if await handshake(host, technique) { return true }
        return await handshake(host, technique)
    }

    func handshake(_ host: String, _ technique: String) async -> Bool {
        guard let ip = await dns.resolve(host) else { return false }
        return await withCheckedContinuation { done in
            DispatchQueue.global(qos: .utility).async {
                done.resume(returning: Probe(technique).run(ip, host, Self.timeout))
            }
        }
    }

    /// A full, certificate-checked handshake: a block page cannot pass for the site.
    /// Secure Transport is deprecated, but it is the only system TLS that lets the
    /// caller write the bytes, which is the whole point here.
    private final class Probe {
        let technique: String
        var fd: Int32 = -1, first = true
        init(_ technique: String) { self.technique = technique }

        func run(_ ip: UInt32, _ host: String, _ limit: Double) -> Bool {
            guard let (s, addr) = Sockets.open(ip, 443, type: SOCK_STREAM) else { return false }
            fd = s
            defer { close(s) }
            Sockets.set(s, IPPROTO_TCP, TCP_NODELAY, 1)
            let end = Sockets.now() + limit
            func wait(_ events: Int32) -> Bool {
                var p = pollfd(fd: s, events: Int16(events), revents: 0)
                return poll(&p, 1, Int32(max(0, (end - Sockets.now()) * 1000))) == 1
            }
            if Sockets.with(addr, { connect(s, $0, $1) }) != 0 {
                guard errno == EINPROGRESS, wait(POLLOUT), Sockets.error(s) == 0 else { return false }
            }
            guard let tls = SSLCreateContext(nil, .clientSide, .streamType) else { return false }
            SSLSetIOFuncs(tls, { ref, data, length in
                let me = Unmanaged<Probe>.fromOpaque(ref).takeUnretainedValue()
                let want = length.pointee
                var got = 0
                while got < want {
                    let n = recv(me.fd, data + got, want - got, 0)
                    if n > 0 { got += n; continue }
                    length.pointee = got
                    return n < 0 && errno == EAGAIN ? errSSLWouldBlock : errSSLClosedAbort
                }
                return noErr
            }, { ref, data, length in
                let me = Unmanaged<Probe>.fromOpaque(ref).takeUnretainedValue()
                let bytes = Bytes(UnsafeRawBufferPointer(start: data, count: length.pointee))
                let chunks = me.first ? Desync.plan(bytes, me.technique) : [Desync.Chunk(data: bytes)]
                me.first = false
                for c in chunks {
                    if c.delay > 0 { usleep(UInt32(c.delay * 1e6)) }
                    if c.ttl > 0 { Sockets.setTTL(me.fd, c.ttl) }
                    let n = c.urgent ? Sockets.sendUrgent(me.fd, c.data) : send(me.fd, c.data, c.data.count, 0)      // a handshake fits the socket buffer
                    if c.ttl > 0 { Sockets.setTTL(me.fd, 64) }
                    if n != c.data.count { return errSSLClosedAbort }
                }
                return noErr
            })
            SSLSetConnection(tls, Unmanaged.passUnretained(self).toOpaque())
            SSLSetPeerDomainName(tls, host, host.utf8.count)
            while true {
                let r = SSLHandshake(tls)
                if r == noErr { return true }
                guard r == errSSLWouldBlock, wait(POLLIN) else { return false }
            }
        }
    }
}
