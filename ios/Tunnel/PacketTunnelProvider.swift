import Network
import NetworkExtension
import os

final class PacketTunnelProvider: NEPacketTunnelProvider {
    private let log = Logger(subsystem: "HenkerDPI", category: "tunnel")
    private let dns = Dns()
    private let monitor = NWPathMonitor()
    private var engine: Engine?
    private var network: String?
    private var tuning: Task<Void, Never>?

    override func startTunnel(options: [String: NSObject]?) async throws {
        dns.systemServers = Self.systemServers()       // before our own replaces them

        let s = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: "127.0.0.1")
        let v4 = NEIPv4Settings(addresses: ["198.18.0.2"], subnetMasks: ["255.255.255.252"])
        v4.includedRoutes = [.default()]
        v4.excludedRoutes = Routes.local.map {
            NEIPv4Route(destinationAddress: Packets.text($0.ip), subnetMask: Packets.text(Routes.mask($0.bits)))
        }
        s.ipv4Settings = v4
        s.dnsSettings = NEDNSSettings(servers: [Packets.text(Engine.gateway)])
        s.dnsSettings?.matchDomains = [""]             // every name, not only some
        s.mtu = NSNumber(value: Engine.mtu)
        try await setTunnelNetworkSettings(s)

        let flow = packetFlow
        let e = Engine(dns: dns) { packets in
            flow.writePackets(packets.map { Data($0) }, withProtocols: Array(repeating: NSNumber(value: AF_INET), count: packets.count))
        }
        engine = e
        e.start()
        read(e)
        monitor.pathUpdateHandler = { [weak self] in self?.pathChanged($0) }
        monitor.start(queue: DispatchQueue(label: "path"))
    }

    private func read(_ e: Engine) {
        packetFlow.readPackets { [weak self] packets, _ in
            e.input(packets.map { Bytes($0) })
            if self?.engine === e { self?.read(e) }
        }
    }

    private func pathChanged(_ path: Network.NWPath) {
        guard path.status == .satisfied, let link = path.availableInterfaces.first(where: { $0.type != .other }) else { return }
        Sockets.needsNAT64 = !path.supportsIPv4 && path.supportsIPv6
        let id = Self.id(link, path)
        if id == network { return }
        dns.forget()
        if network != nil { engine?.networkChanged() }
        network = id
        tune(id)
    }

    /// The IPv4 router tells Wi-Fi networks apart. IPv6 details arrive later and change on
    /// their own, as everything does on cellular; each change would cut open connections.
    private static func id(_ link: NWInterface, _ path: Network.NWPath) -> String {
        if link.type == .cellular { return "cellular" }
        let v4 = path.gateways.filter { if case .hostPort(.ipv4, _) = $0 { return true } else { return false } }
        return "\(link.type)|" + (v4.isEmpty ? path.gateways : v4).map { "\($0)" }.sorted().joined(separator: ",")
    }

    /// Use what this network is known to need, else measure it while traffic already flows.
    private func tune(_ id: String) {
        tuning?.cancel()
        let known = UserDefaults.standard.dictionary(forKey: "techniques") as? [String: String] ?? [:]
        if let t = known[id], Desync.techniques.contains(t) {
            engine?.technique = t
            return
        }
        engine?.technique = Desync.techniques[0]
        tuning = Task { [dns, log, weak self] in
            let (best, sure) = await Tuner(dns: dns, cancelled: { Task.isCancelled }).choose()
            if Task.isCancelled { return }
            self?.engine?.technique = best
            log.info("technique \(best, privacy: .public) sure=\(sure)")
            if sure {
                var all = UserDefaults.standard.dictionary(forKey: "techniques") as? [String: String] ?? [:]
                all[id] = best
                UserDefaults.standard.set(all, forKey: "techniques")
            }
        }
    }

    override func stopTunnel(with reason: NEProviderStopReason) async {
        monitor.cancel()
        tuning?.cancel()
        let e = engine
        engine = nil
        e?.stop()
    }

    override func handleAppMessage(_ message: Data) async -> Data? {
        Data(String(engine?.bypassed ?? 0).utf8)
    }

    /// The network's own IPv4 resolvers, for names only they know.
    private static func systemServers() -> [String] {
        guard let text = try? String(contentsOfFile: "/etc/resolv.conf", encoding: .utf8) else { return [] }
        return text.split(separator: "\n").filter { $0.hasPrefix("nameserver ") }
            .map { String($0.dropFirst(11)) }.filter { $0.split(separator: ".").count == 4 }
    }
}
