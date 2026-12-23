import NetworkExtension

/// The app's side of the tunnel. "VPN" is only iOS's name for it: traffic goes
/// straight to its server, and the work happens in the extension on this phone.
@MainActor
final class Tunnel: ObservableObject {
    enum Phase { case off, starting, on }

    @Published private(set) var phase = Phase.off
    @Published private(set) var bypassed = 0
    @Published private(set) var problem: String?
    @Published var autostart = UserDefaults.standard.bool(forKey: "autostart") {
        didSet {
            UserDefaults.standard.set(autostart, forKey: "autostart")
            if phase != .off { Task { try? await configure(onDemand: autostart) } }
        }
    }

    private var manager: NETunnelProviderManager?
    var since: Date? { manager?.connection.connectedDate }

    init() {
        NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.update() }
        }
        Task {
            manager = try? await NETunnelProviderManager.loadAllFromPreferences().first
            update()
        }
    }

    func toggle() {
        problem = nil
        Task { phase == .off ? await start() : await stop() }
    }

    private func start() async {
        phase = .starting
        do {
            try await configure(onDemand: autostart)
        } catch {
            phase = .off
            problem = "denied"
            return
        }
        do { try manager?.connection.startVPNTunnel() } catch { phase = .off; problem = "failed" }
    }

    private func stop() async {
        // While on-demand is set, iOS would bring the tunnel straight back up.
        try? await configure(onDemand: false)
        manager?.connection.stopVPNTunnel()
    }

    /// On-demand is how iOS starts a tunnel by itself after a restart.
    private func configure(onDemand: Bool) async throws {
        let m = manager ?? NETunnelProviderManager()
        let p = NETunnelProviderProtocol()
        p.providerBundleIdentifier = Bundle.main.object(forInfoDictionaryKey: "HDPITunnelBundleID") as? String
        p.serverAddress = "HenkerDPI"
        m.protocolConfiguration = p
        m.localizedDescription = "HenkerDPI Lite"
        m.isEnabled = true
        m.onDemandRules = [NEOnDemandRuleConnect()]
        m.isOnDemandEnabled = onDemand
        try await m.saveToPreferences()
        try await m.loadFromPreferences()              // without it the first start fails
        manager = m
    }

    private func update() {
        switch manager?.connection.status {
        case .connected, .reasserting: phase = .on
        case .connecting: phase = .starting
        default: phase = .off
        }
    }

    func refresh() async {
        guard phase == .on, let s = manager?.connection as? NETunnelProviderSession else { return }
        let reply: Data? = await withCheckedContinuation { done in
            do { try s.sendProviderMessage(Data([1])) { done.resume(returning: $0) } } catch { done.resume(returning: nil) }
        }
        if let reply, let n = Int(String(decoding: reply, as: UTF8.self)) { bypassed = n }
    }
}
