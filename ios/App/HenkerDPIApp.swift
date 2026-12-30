import SwiftUI

@main
struct HenkerDPIApp: App {
    var body: some Scene {
        WindowGroup { MainView() }
    }
}

extension Color {
    private init(_ dark: UInt32, _ light: UInt32) {
        self.init(UIColor { t in
            let hex = t.userInterfaceStyle == .dark ? dark : light
            return UIColor(red: Double(hex >> 16) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255, alpha: 1)
        })
    }
    static let accent = Color(0x3DDC84, 0x0B7F43), page = Color(0x0A0B0D, 0xF4F5F7)
    static let card = Color(0x141518, 0xFFFFFF), line = Color(0x24262B, 0xDCE0E6)
    static let text = Color(0xF4F6F9, 0x14161A), text2 = Color(0x9499A6, 0x5B6170)
    static let bad = Color(0xFF7A70, 0xC0342B)
}

/// The Lite page, natively: one button and one status line. The rest is behind the two icons.
struct MainView: View {
    @StateObject private var tunnel = Tunnel()
    @StateObject private var settings = Settings()
    @State private var showsSettings = false
    @State private var showsLog = false
    @Environment(\.scenePhase) private var scene
    /// Fixed: a clock that starts at `.now` is a new clock each time the page is drawn, and draws it again.
    private static let clock = Date()

    var body: some View {
        TimelineView(.periodic(from: Self.clock, by: 1)) { time in
            VStack(spacing: 0) {
                (Text("HENKER").foregroundColor(.text) + Text("DPI").foregroundColor(.accent))
                    .font(.title2.bold())
                    .accessibilityLabel("HenkerDPI")
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .overlay(alignment: .leading) { icon("list.bullet", "log") { showsLog = true } }
                    .overlay(alignment: .trailing) { icon("gearshape", "settings") { showsSettings = true } }
                Spacer()
                PowerButton(on: tunnel.phase == .on) { tunnel.toggle(settings.options) }
                    .disabled(tunnel.phase == .starting || tunnel.phase == .stopping)
                Text(LocalizedStringKey(title))
                    .font(.title2.bold())
                    .foregroundColor(tunnel.phase == .on ? .text : .text2)
                    .padding(.top, 36)
                detail(time.date)
                    .font(.subheadline).monospacedDigit()
                    .foregroundColor(.text2)
                    .multilineTextAlignment(.center)
                    .padding(.top, 6)
                Spacer()
                HStack(spacing: 8) { chip(settings.allSites ? "sites" : "sites.some"); chip("dns") }
            }
            .padding(24)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
            .task(id: time.date) { if scene == .active { await tunnel.refresh() } }
        }
        .background(Color.page.ignoresSafeArea())
        .sheet(isPresented: $showsSettings) { SettingsView(settings: settings, tunnel: tunnel) }
        .sheet(isPresented: $showsLog) { LogView(tunnel: tunnel) }
        .onAppear(perform: settings.dress)
        .onChange(of: settings.theme) { _ in settings.dress() }
        .onChange(of: settings.options) { tunnel.apply($0) }
    }

    private var title: String {
        switch tunnel.phase {
        case .on: return "on"
        case .starting: return "starting"
        case .stopping: return "stopping"
        case .off: return "off"
        }
    }

    private func detail(_ now: Date) -> Text {
        guard tunnel.phase == .on else { return Text(LocalizedStringKey(tunnel.phase == .off ? tunnel.problem ?? "tap" : " ")) }
        let s = max(0, Int(now.timeIntervalSince(tunnel.since ?? now)))
        let time = s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                             : String(format: "%d:%02d", s / 60, s % 60)
        return Text(String(format: NSLocalizedString("stats", comment: ""), time, tunnel.bypassed.formatted()))
    }

    private func icon(_ image: String, _ name: LocalizedStringKey, tap: @escaping () -> Void) -> some View {
        Button(action: tap) {
            Image(systemName: image).font(.title3).foregroundColor(.text2)
                .frame(width: 44, height: 44).contentShape(Rectangle())
        }
        .accessibilityLabel(Text(name))
    }

    private func chip(_ key: LocalizedStringKey) -> some View {
        Text(key).font(.footnote).foregroundColor(.text2)
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(Capsule().fill(Color.card))
            .overlay(Capsule().stroke(Color.line))
    }
}

private struct PowerButton: View {
    let on: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "power")
                .font(.system(size: 58, weight: .medium))
                .foregroundColor(on ? .accent : .text2)
                .frame(width: 164, height: 164)
                .background(Circle().fill(Color.card))
                .overlay(Circle().stroke(on ? Color.accent : Color.line, lineWidth: 2))
                .shadow(color: .accent.opacity(on ? 0.45 : 0), radius: 28)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .animation(.easeOut(duration: 0.25), value: on)
        .accessibilityLabel(Text("toggle"))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}
