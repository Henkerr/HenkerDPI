import SwiftUI

/// The live log: where each connection went and how it ended.
struct LogView: View {
    @ObservedObject var tunnel: Tunnel
    @State private var word = ""
    @State private var wanted: Journal.End?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene

    private var lines: [Journal.Line] {
        let w = word.trimmingCharacters(in: .whitespaces)
        return tunnel.lines.filter { (wanted == nil || $0.end == wanted) && (w.isEmpty || $0.host.localizedCaseInsensitiveContains(w)) }
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(lines, content: row)
                } header: {
                    Picker("log", selection: $wanted) {
                        Text("log.all").tag(Journal.End?.none)
                        ForEach([Journal.End.bypass, .pass, .fail], id: \.self) { Text(Self.name($0)).tag(Optional($0)) }
                    }
                    .pickerStyle(.segmented)
                    .textCase(nil)
                    .listRowInsets(EdgeInsets(top: 4, leading: 0, bottom: 12, trailing: 0))
                } footer: {
                    Text("log.why")
                }
            }
            .overlay {
                if lines.isEmpty {
                    Text(tunnel.phase != .on ? "log.off" : tunnel.lines.isEmpty ? "log.empty" : "log.none")
                        .foregroundColor(.text2).multilineTextAlignment(.center).padding(32)
                }
            }
            .searchable(text: $word, placement: .navigationBarDrawer(displayMode: .always), prompt: "log.search")
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .navigationTitle("log")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("log.clear") { Task { await tunnel.readLog(clear: true) } }.disabled(tunnel.lines.isEmpty)
                }
                ToolbarItem(placement: .confirmationAction) { Button("done") { dismiss() } }
            }
        }
        .tint(.accent)
        .task {
            while !Task.isCancelled {
                if scene != .background { await tunnel.readLog() }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
        .onDisappear(perform: tunnel.forgetLog)
    }

    private static func name(_ end: Journal.End) -> LocalizedStringKey {
        end == .method ? "method" : LocalizedStringKey("log." + end.rawValue)
    }

    private func row(_ l: Journal.Line) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            // A site name comes from the network: shown as it is, never read as a key or a link.
            (l.end == .method ? Text(SettingsView.name(l.host)) : Text(verbatim: l.host))
                .lineLimit(1).truncationMode(.middle)
            (Text(l.at, format: .dateTime.hour().minute().second()) + Text(verbatim: " · ") + Text(Self.name(l.end))
                + Text(verbatim: l.n > 1 ? " ×\(l.n)" : ""))
                .font(.footnote).monospacedDigit()
                .foregroundColor(l.end == .bypass ? .accent : l.end == .fail ? .bad : .text2)
        }
        .accessibilityElement(children: .combine)
    }
}
