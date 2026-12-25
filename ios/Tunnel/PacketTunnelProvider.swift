import Network
import NetworkExtension
import os

final class PacketTunnelProvider: NEPacketTunnelProvider {
    private let log = Logger(subsystem: "HenkerDPI", category: "tunnel")
    private let dns = Dns()
    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "path")   // owns everything below
    private var engine: Engine?
    private var network: String?
    private var tuning: Task<Void, Never>?
    private var measuring = false, round = 0
    private var chosen = Options()

    override func startTunnel(options: [String: NSObject]?) async throws {
        // The app hands over its settings when it starts the tunnel. Started from iOS
        // Settings there are none, so the last ones are kept on this side as well.
        if let d = options?["options"] as? Data { UserDefaults.standard.set(d, forKey: "options") }
        chosen = Self.decode(UserDefaults.standard.data(forKey: "options"))
        dns.prefer(chosen.resolver)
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
        e.sites = chosen.sites
        e.start()
        read(e)
        monitor.pathUpdateHandler = { [weak self] in self?.pathChanged($0) }
        monitor.start(queue: queue)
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

    /// Use what was chosen or what this network is known to need, else measure it while
    /// traffic already flows.
    private func tune(_ id: String) {
        tuning?.cancel()
        measuring = false
        round += 1
        if let t = chosen.technique {
            use(t)
            return
        }
        let known = UserDefaults.standard.dictionary(forKey: "techniques") as? [String: String] ?? [:]
        if let t = known[id], Desync.techniques.contains(t) {
            use(t)
            return
        }
        engine?.technique = Desync.techniques[0]
        measuring = true
        tuning = Task { [dns, queue, round, weak self] in
            let (best, sure) = await Tuner(dns: dns, cancelled: { Task.isCancelled }).choose()
            queue.async { if self?.round == round { self?.measured(id, best, sure) } }
        }
    }

    private func use(_ technique: String) {
        engine?.technique = technique
        engine?.journal.add(technique, .method)
    }

    private func measured(_ id: String, _ best: String, _ sure: Bool) {
        measuring = false
        use(best)
        log.info("technique \(best, privacy: .public) sure=\(sure)")
        if sure {
            var all = UserDefaults.standard.dictionary(forKey: "techniques") as? [String: String] ?? [:]
            all[id] = best
            UserDefaults.standard.set(all, forKey: "techniques")
        }
    }

    private static func decode(_ d: Data?) -> Options {
        var o = d.flatMap { try? JSONDecoder().decode(Options.self, from: $0) } ?? Options()
        if let t = o.technique, !Options.techniques.contains(t) { o.technique = nil }
        return o
    }

    /// Settings changed while on: they count from the next connection.
    private func apply(_ d: Data) {
        let new = Self.decode(d), retune = new.technique != chosen.technique
        UserDefaults.standard.set(d, forKey: "options")
        chosen = new
        dns.prefer(new.resolver)
        engine?.sites = new.sites
        if retune, let network { tune(network) }
    }

    override func stopTunnel(with reason: NEProviderStopReason) async {
        monitor.cancel()
        let e = queue.sync { () -> Engine? in
            tuning?.cancel()
            round += 1
            defer { engine = nil }
            return engine
        }
        e?.stop()
    }

    /// First byte: 1 only asks for the numbers, 2 brings new settings, 3 measures the line again.
    /// 4 asks for the log instead, 5 empties it first.
    override func handleAppMessage(_ message: Data) async -> Data? {
        await withCheckedContinuation { done in
            queue.async { [self] in
                switch message.first {
                case 2: apply(Data(message.dropFirst()))
                case 3:
                    UserDefaults.standard.removeObject(forKey: "techniques")
                    if let network { tune(network) }
                case 4, 5:
                    if message.first == 5 { engine?.journal.clear() }
                    return done.resume(returning: try? JSONEncoder().encode(engine?.journal.all ?? []))
                default: break
                }
                let e = engine
                done.resume(returning: Data("\(e?.bypassed ?? 0) \(e?.technique ?? "") \(measuring ? 1 : 0)".utf8))
            }
        }
    }

    /// The network's own IPv4 resolvers, for names only they know.
    private static func systemServers() -> [String] {
        guard let text = try? String(contentsOfFile: "/etc/resolv.conf", encoding: .utf8) else { return [] }
        return text.split(separator: "\n").filter { $0.hasPrefix("nameserver ") }
            .map { String($0.dropFirst(11)) }.filter { $0.split(separator: ".").count == 4 }
    }
}
