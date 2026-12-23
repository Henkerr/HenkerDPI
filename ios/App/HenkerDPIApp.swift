import SwiftUI

@main
struct HenkerDPIApp: App {
    var body: some Scene {
        WindowGroup { MainView().preferredColorScheme(.dark) }
    }
}

private extension Color {
    init(_ hex: UInt32) {
        self.init(red: Double(hex >> 16) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255)
    }
    static let accent = Color(0x3DDC84), card = Color(0x141518), line = Color(0x24262B)
    static let text = Color(0xF4F6F9), text2 = Color(0x9499A6)
}

/// The Lite page, natively: one button, one status line, one switch.
struct MainView: View {
    @StateObject private var tunnel = Tunnel()
    @Environment(\.scenePhase) private var scene

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { time in
            VStack(spacing: 0) {
                (Text("HENKER").foregroundColor(.text) + Text("DPI").foregroundColor(.accent))
                    .font(.title2.bold())
                    .accessibilityLabel("HenkerDPI")
                Spacer()
                PowerButton(on: tunnel.phase == .on, action: tunnel.toggle)
                    .disabled(tunnel.phase == .starting)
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
                HStack(spacing: 8) { chip("sites"); chip("dns") }
                Toggle("autostart", isOn: $tunnel.autostart)
                    .foregroundColor(.text)
                    .tint(.accent)
                    .padding(.horizontal, 16).padding(.vertical, 14)
                    .background(RoundedRectangle(cornerRadius: 14).fill(Color.card))
                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.line))
                    .padding(.top, 20)
            }
            .padding(24)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
            .task(id: time.date) { if scene == .active { await tunnel.refresh() } }
        }
        .background(Color("Background").ignoresSafeArea())
    }

    private var title: String {
        switch tunnel.phase { case .on: return "on"; case .starting: return "starting"; case .off: return "off" }
    }

    private func detail(_ now: Date) -> Text {
        guard tunnel.phase == .on else { return Text(LocalizedStringKey(tunnel.phase == .starting ? " " : tunnel.problem ?? "tap")) }
        let s = max(0, Int(now.timeIntervalSince(tunnel.since ?? now)))
        let time = s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                             : String(format: "%d:%02d", s / 60, s % 60)
        return Text(String(format: NSLocalizedString("stats", comment: ""), time, tunnel.bypassed.formatted()))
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
