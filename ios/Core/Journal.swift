import Foundation

/// What happened to each connection, for the person to look at. Only in memory: never
/// written to storage, and gone with the engine when protection goes off.
final class Journal: @unchecked Sendable {
    enum End: String, Codable {
        case bypass                                    // blocked by the line, and opened anyway
        case pass                                      // went out as the app wrote it
        case fail                                      // never answered
        case method                                    // host is the technique in use from here on
    }

    /// `n` connections in a row to the same place with the same end; `at` is the latest.
    struct Line: Codable, Equatable, Identifiable {
        let id: Int
        var at: Date
        let host: String, end: End
        var n = 1
    }

    private static let most = 300
    private let lock = NSLock()
    private var lines: [Line] = [], next = 0           // newest last

    func add(_ host: String, _ end: End, at: Date = Date()) {
        lock.withLock {
            if let l = lines.last, l.host == host, l.end == end {
                lines[lines.count - 1].n += 1
                lines[lines.count - 1].at = at
                return
            }
            lines.append(Line(id: next, at: at, host: host, end: end))
            next += 1
            if lines.count > Self.most { lines.removeFirst() }
        }
    }

    /// Newest first.
    var all: [Line] { lock.withLock { lines.reversed() } }

    func clear() { lock.withLock { lines = [] } }
}
