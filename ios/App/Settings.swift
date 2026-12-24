import SwiftUI

/// The person's choices. Untouched, everything is automatic.
@MainActor
final class Settings: ObservableObject {
    enum Theme: String, CaseIterable { case dark, light, system }

    @AppStorage("theme") var theme = Theme.dark
    @AppStorage("technique") var technique = ""        // empty: automatic
    @AppStorage("resolver") var resolver = Options.resolvers[0]
    @AppStorage("allSites") var allSites = true
    @AppStorage("groups") private var stored = Settings.order.joined(separator: ",")
    @AppStorage("ownSites") var ownSites = ""

    static let order = ["discord", "social", "video", "ai", "wiki", "media", "dev", "vpn"]
    private static let groups: [String: [String]] = {
        guard let u = Bundle.main.url(forResource: "sites", withExtension: "json"), let d = try? Data(contentsOf: u) else { return [:] }
        return (try? JSONDecoder().decode([String: [String]].self, from: d)) ?? [:]
    }()

    private var chosen: Set<String> { Set(stored.split(separator: ",").map(String.init)) }

    func group(_ id: String) -> Binding<Bool> {
        Binding { self.chosen.contains(id) } set: { on in
            self.stored = Self.order.filter { $0 == id ? on : self.chosen.contains($0) }.joined(separator: ",")
        }
    }

    var options: Options {
        let sites = Set(chosen.flatMap { Self.groups[$0] ?? [] } + Options.names(ownSites))
        return Options(technique: technique.isEmpty ? nil : technique, resolver: resolver, sites: allSites ? nil : sites)
    }

    func reset() {
        theme = .dark; technique = ""; resolver = Options.resolvers[0]
        allSites = true; stored = Self.order.joined(separator: ","); ownSites = ""
    }

    /// On the window, so that sheets follow at once; preferredColorScheme leaves them behind.
    func dress() {
        let style: UIUserInterfaceStyle = theme == .system ? .unspecified : theme == .dark ? .dark : .light
        for case let s as UIWindowScene in UIApplication.shared.connectedScenes {
            s.windows.forEach { $0.overrideUserInterfaceStyle = style }
        }
    }
}

struct SettingsView: View {
    @ObservedObject var settings: Settings
    @ObservedObject var tunnel: Tunnel
    @Environment(\.dismiss) private var dismiss

    static func name(_ technique: String) -> LocalizedStringKey {
        technique.isEmpty ? "method.auto" : LocalizedStringKey("method." + technique)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("look") {
                    Picker("look", selection: $settings.theme) {
                        ForEach(Settings.Theme.allCases, id: \.self) { Text(LocalizedStringKey("look." + $0.rawValue)) }
                    }
                    .pickerStyle(.segmented)
                }
                Section {
                    Picker("method", selection: $settings.technique) {
                        ForEach([""] + Options.techniques, id: \.self) { Text(Self.name($0)) }
                    }
                    if settings.technique.isEmpty {
                        if tunnel.phase == .on {
                            LabeledContent("method.now") {
                                Text(tunnel.measuring || tunnel.technique.isEmpty ? "measuring" : Self.name(tunnel.technique))
                            }
                        }
                        Button("measure", action: tunnel.measureAgain)
                            .disabled(tunnel.phase != .on || tunnel.measuring)
                    }
                } header: { Text("connection") } footer: {
                    Text(settings.technique.isEmpty && tunnel.phase != .on ? "method.off" : "method.why")
                }
                Section {
                    Picker("dns", selection: $settings.resolver) {
                        ForEach(Array(zip(Options.resolvers, ["Cloudflare", "Google", "Quad9"])), id: \.0) { Text(verbatim: $1) }
                    }
                } footer: { Text("dns.why") }
                Section {
                    NavigationLink { SitesView(settings: settings) } label: {
                        LabeledContent("sites.title") { Text(settings.allSites ? "sites" : "sites.some") }
                    }
                }
                Section("about") {
                    LabeledContent("version", value: Self.version)
                    NavigationLink("privacy") { PrivacyView() }
                    Link("help", destination: URL(string: "https://github.com/Henkerr/HenkerDPI/issues")!)
                    Link("source", destination: URL(string: "https://github.com/Henkerr/HenkerDPI")!)
                }
                Section { Button("reset", role: .destructive, action: settings.reset) }
            }
            .navigationTitle("settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("done") { dismiss() } } }
        }
        .tint(.accent)
    }

    private static var version: String {
        let i = Bundle.main.infoDictionary ?? [:]
        return "\(i["CFBundleShortVersionString"] ?? "") (\(i["CFBundleVersion"] ?? ""))"
    }
}

private struct SitesView: View {
    @ObservedObject var settings: Settings

    var body: some View {
        Form {
            Section { Toggle("sites", isOn: $settings.allSites) } footer: { Text("sites.why") }
            if !settings.allSites {
                Section("sites.groups") {
                    ForEach(Settings.order, id: \.self) { Toggle(LocalizedStringKey("group." + $0), isOn: settings.group($0)) }
                }
                Section {
                    TextField("roblox.com, wattpad.com", text: $settings.ownSites, axis: .vertical)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                } header: { Text("sites.own") } footer: {
                    Text(verbatim: NSLocalizedString(settings.options.sites?.isEmpty == true ? "sites.none" : "sites.own.why", comment: ""))
                }
            }
        }
        .navigationTitle("sites.title")
        .tint(.accent)
    }
}

/// docs/privacy.html in short; keep the two saying the same.
private struct PrivacyView: View {
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                ForEach(["none", "vpn", "dns", "probe", "kept"], id: \.self) {
                    Text(verbatim: NSLocalizedString("privacy." + $0, comment: ""))        // as a key, names would turn into links
                }
            }
            .frame(maxWidth: 600, alignment: .leading)
            .padding(24)
            .frame(maxWidth: .infinity)
        }
        .navigationTitle("privacy")
    }
}
