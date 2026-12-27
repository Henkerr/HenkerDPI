import NetworkExtension

/// The app's side of the tunnel. "VPN" is only iOS's name for it: traffic goes
/// straight to its server, and the work happens in the extension on this phone.
@MainActor
final class Tunnel: ObservableObject {
    enum Phase { case off, starting, on, stopping }

    @Published private(set) var phase = Phase.off
    @Published private(set) var bypassed = 0
    @Published private(set) var technique = ""         // in use now
    @Published private(set) var measuring = false
    @Published private(set) var problem: String?
    @Published private(set) var lines: [Journal.Line] = []       // only while the log is open

    private var manager: NETunnelProviderManager?
    private var busy = false                           // between the tap and iOS taking over
    var since: Date? { manager?.connection.connectedDate }

    init() {
        NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.update() }
        }
        Task {
            manager = try? await current()
            // Set by the "Start on boot" switch of earlier builds: iOS would turn us on by itself.
            if manager?.isOnDemandEnabled == true { try? await configure() }
            update()
        }
    }

    func toggle(_ options: Options) {
        problem = nil
        Task { phase == .off ? await start(options) : await stop() }
    }

    private func start(_ options: Options) async {
        phase = .starting
        busy = true
        defer { busy = false; update() }
        do { try await configure() } catch { problem = "denied"; return }
        let o = (try? JSONEncoder().encode(options)).map { ["options": $0 as NSData] }
        do { try manager?.connection.startVPNTunnel(options: o) } catch { problem = "failed" }
    }

    private func stop() async {
        phase = .stopping
        busy = true
        defer { busy = false; update() }
        manager = (try? await current()) ?? manager
        // Anything on-demand left over would bring the tunnel straight back up.
        if manager?.isOnDemandEnabled == true {
            do { try await configure() } catch { try? await configure() }
        }
        manager?.connection.stopVPNTunnel()
    }

    /// The one configuration, read again each time: a copy that Settings or iOS has changed
    /// since cannot be saved. A second one, from a tap before the first was loaded, could
    /// keep running unseen.
    private func current() async throws -> NETunnelProviderManager? {
        let all = try await NETunnelProviderManager.loadAllFromPreferences()
        let running = all.first { ![.invalid, .disconnected].contains($0.connection.status) }
        let keep = running ?? all.first { $0.isEnabled } ?? all.first
        for m in all where m !== keep { try? await m.removeFromPreferences() }
        return keep
    }

    /// Never on-demand: only the button turns protection on, so off stays off.
    private func configure() async throws {
        let m = try await current() ?? NETunnelProviderManager()
        let p = NETunnelProviderProtocol()
        p.providerBundleIdentifier = Bundle.main.object(forInfoDictionaryKey: "HDPITunnelBundleID") as? String
        p.serverAddress = "HenkerDPI"
        m.protocolConfiguration = p
        m.localizedDescription = "HenkerDPI Lite"
        m.isEnabled = true
        m.onDemandRules = nil
        m.isOnDemandEnabled = false
        try await m.saveToPreferences()
        try await m.loadFromPreferences()              // without it the first start fails
        manager = m
    }

    /// "Off" is shown only once iOS says the tunnel is down.
    private func update() {
        if busy { return }
        let now: Phase
        switch manager?.connection.status {
        case .connected, .reasserting: now = .on
        case .connecting: now = .starting
        case .disconnecting: now = .stopping
        default: now = .off
        }
        set(\.phase, now)
        if now != .on { set(\.measuring, false); set(\.technique, ""); set(\.lines, []) }
    }

    /// Setting a published value draws the page again even when it is the same as before.
    private func set<T: Equatable>(_ key: ReferenceWritableKeyPath<Tunnel, T>, _ value: T) {
        if self[keyPath: key] != value { self[keyPath: key] = value }
    }

    func refresh() async {
        update()                                       // a change while the app slept is not announced
        await tell(Data([1]))
    }

    /// Settings changed. While off there is nobody to tell: the next start brings them along.
    func apply(_ options: Options) {
        guard let d = try? JSONEncoder().encode(options) else { return }
        Task { await tell(Data([2]) + d) }
    }

    func measureAgain() {
        measuring = true
        Task { await tell(Data([3])) }
    }

    func readLog(clear: Bool = false) async {
        guard let d = await ask(Data([clear ? 5 : 4])), phase == .on,
              let new = try? JSONDecoder().decode([Journal.Line].self, from: d) else { return }
        if new != lines { lines = new }
    }

    func forgetLog() { set(\.lines, []) }

    private func ask(_ message: Data) async -> Data? {
        guard phase == .on, let s = manager?.connection as? NETunnelProviderSession else { return nil }
        return await withCheckedContinuation { done in
            do { try s.sendProviderMessage(message) { done.resume(returning: $0) } } catch { done.resume(returning: nil) }
        }
    }

    private func tell(_ message: Data) async {
        let f = String(decoding: await ask(message) ?? Data(), as: UTF8.self).split(separator: " ", omittingEmptySubsequences: false)
        guard f.count == 3, phase == .on else { return }
        set(\.bypassed, Int(f[0]) ?? 0)
        set(\.technique, String(f[1]))
        set(\.measuring, f[2] == "1")
    }
}
