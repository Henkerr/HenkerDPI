package com.henkerr.henkerdpi.lite

/**
 * What happened to each connection, for the person to look at. Only in memory: never
 * written to storage, and gone when protection goes off.
 */
object Journal {
    const val BYPASS = "bypass"                        // blocked by the line, and opened anyway
    const val PASS = "pass"                            // went out as the app wrote it
    const val FAIL = "fail"                            // never answered
    const val METHOD = "method"                        // host is the technique in use from here on

    /** [n] connections in a row to the same place with the same end; [at] is the latest. */
    class Line(val at: Long, val host: String, val act: String, val n: Int)

    private const val MOST = 300
    private val lines = ArrayDeque<Line>()             // newest first
    @Volatile var version = 0; private set

    @Synchronized fun add(host: String, act: String, at: Long = System.currentTimeMillis()) {
        val last = lines.firstOrNull()
        if (last != null && last.host == host && last.act == act) lines[0] = Line(at, host, act, last.n + 1)
        else lines.addFirst(Line(at, host, act, 1))
        if (lines.size > MOST) lines.removeLast()
        version++
    }

    @Synchronized fun all(): List<Line> = lines.toList()

    @Synchronized fun clear() { lines.clear(); version++ }
}
