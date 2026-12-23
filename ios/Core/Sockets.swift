import Foundation

/// The few BSD socket calls the engine and the tuner share.
enum Sockets {
    /// A non-blocking socket and the address to use with it. On a network without
    /// IPv4 the system maps the address to its NAT64 form, and the family changes.
    static func open(_ ip: UInt32, _ port: Int, type: Int32) -> (fd: Int32, addr: Data)? {
        guard let (family, addr) = address(ip, port) else { return nil }
        let fd = socket(family, type, 0)
        guard fd >= 0 else { return nil }
        prepare(fd)
        return (fd, addr)
    }

    static func prepare(_ fd: Int32) {
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)
        set(fd, SOL_SOCKET, SO_NOSIGPIPE, 1)
    }

    /// Set by the owner when the current network has no IPv4 of its own.
    static var needsNAT64 = false

    static func address(_ ip: UInt32, _ port: Int) -> (Int32, Data)? {
        if needsNAT64 {
            var hints = addrinfo(), list: UnsafeMutablePointer<addrinfo>?
            hints.ai_flags = AI_DEFAULT
            hints.ai_socktype = SOCK_STREAM
            if getaddrinfo(Packets.text(ip), String(port), &hints, &list) == 0, let a = list {
                defer { freeaddrinfo(list) }
                return (a.pointee.ai_family, Data(bytes: a.pointee.ai_addr, count: Int(a.pointee.ai_addrlen)))
            }
        }
        var a = sockaddr_in()
        a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        a.sin_family = sa_family_t(AF_INET)
        a.sin_port = in_port_t(port).bigEndian
        a.sin_addr.s_addr = ip.bigEndian
        return (AF_INET, Data(bytes: &a, count: MemoryLayout<sockaddr_in>.size))
    }

    static func with<T>(_ addr: Data, _ body: (UnsafePointer<sockaddr>, socklen_t) -> T) -> T {
        addr.withUnsafeBytes { body($0.bindMemory(to: sockaddr.self).baseAddress!, socklen_t(addr.count)) }
    }

    static func set(_ fd: Int32, _ level: Int32, _ name: Int32, _ value: Int32) {
        var v = value
        setsockopt(fd, level, name, &v, socklen_t(MemoryLayout<Int32>.size))
    }

    /// Sends all of `data` plus one urgent junk byte. Returns as `send` does, without that byte.
    static func sendUrgent(_ fd: Int32, _ data: Bytes) -> Int {
        let n = send(fd, data + [97], data.count + 1, MSG_OOB)
        if n >= 0, n <= data.count { errno = EPIPE; return -1 }     // cut short: beyond repair
        return n < 0 ? n : data.count
    }

    static func setTTL(_ fd: Int32, _ ttl: Int32) {
        set(fd, IPPROTO_IP, IP_TTL, ttl)                  // one of the two applies
        set(fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, ttl)
    }

    static func error(_ fd: Int32) -> Int32 {
        var e: Int32 = 0, n = socklen_t(MemoryLayout<Int32>.size)
        getsockopt(fd, SOL_SOCKET, SO_ERROR, &e, &n)
        return e
    }

    static func now() -> Double { Double(clock_gettime_nsec_np(CLOCK_MONOTONIC)) / 1e9 }
}
