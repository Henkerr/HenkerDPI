import Foundation

/// What the person chose in Settings, as the tunnel needs it. Everything left alone
/// means "decide yourself", which is how the app starts out.
struct Options: Codable, Equatable {
    /// All of Desync.techniques except "none".
    static let techniques = ["tlsrec", "tlsrec+split", "split:sni", "split:record", "disorder", "oob"]
    static let resolvers = ["1.1.1.1", "8.8.8.8", "9.9.9.9"]

    var technique: String?                             // nil: measure the line
    var resolver: String?                              // the one asked first
    var sites: Set<String>?                            // nil: every site

    /// Whether `host` or a domain above it was chosen.
    static func covers(_ sites: Set<String>?, _ host: String?) -> Bool {
        guard let sites else { return true }
        guard var name = host?.lowercased()[...] else { return false }
        while true {
            if sites.contains(String(name)) { return true }
            guard let dot = name.firstIndex(of: ".") else { return false }
            name = name[name.index(after: dot)...]
        }
    }

    /// Site names out of whatever was typed or pasted: addresses, commas, new lines.
    static func names(_ text: String) -> [String] {
        var out: [String] = []
        for word in text.lowercased().split(whereSeparator: { $0.isWhitespace || $0 == "," || $0 == ";" }) {
            var w = String(word)
            if let r = w.range(of: "://") { w = String(w[r.upperBound...]) }
            w = String(w.prefix { !"/?#:".contains($0) })
            if w.hasPrefix("www.") { w = String(w.dropFirst(4)) }
            w = w.trimmingCharacters(in: CharacterSet(charactersIn: "."))
            if w.contains("."), !out.contains(w) { out.append(w) }
        }
        return out
    }
}
