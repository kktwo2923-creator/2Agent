package com.openminis.app.ui.chat

/** Manual JVM benchmark. No device, app or test runner required. */
object ComposerMentionBenchmark {
    @JvmStatic fun main(args: Array<String>) {
        println("case,round,order,events,original_ns,optimized_ns")
        for ((name, draft) in listOf(
            "cjk32k" to "草稿".repeat(16000),
            "cjk2k" to "连续输入".repeat(500),
            "spaced" to "short words ".repeat(2500),
            "mention" to "草稿".repeat(16000) + " ＠文件",
            "earlyMarker" to "@a " + "草稿".repeat(16000),
        )) {
            val events = Array(32) { draft + "拼".repeat(it) }
            val loops = if (name == "spaced" || name == "mention") 3000 else 8
            var expected = 0L
            for (s in events) {
                val anchor = originalMentionAnchor(s, s.length)
                check(ComposerMention.anchor(s, s.length) == anchor)
                expected += anchor
            }
            fun run(fast: Boolean): Long {
                var sum = 0L
                val start = System.nanoTime()
                repeat(loops) {
                    for (s in events) {
                        sum += if (fast) ComposerMention.anchor(s, s.length) else originalMentionAnchor(s, s.length)
                    }
                }
                val elapsed = System.nanoTime() - start
                check(sum == expected * loops)
                return elapsed
            }
            repeat(6) { run(false); run(true) }
            repeat(15) { round ->
                val reverse = round % 2 == 1
                val x = run(reverse)
                val y = run(!reverse)
                val row = if (reverse) "BA,${events.size * loops},$y,$x" else "AB,${events.size * loops},$x,$y"
                println("$name,$round,$row")
            }
        }
    }
}

/** Independent reference: retain v57's exact nearest-marker and whitespace rules. */
internal fun originalMentionAnchor(text: String, caret: Int): Int {
    var i = caret.coerceIn(0, text.length)
    while (i > 0) {
        val prev = i - 1
        val c = text[prev]
        if (c.isWhitespace()) break
        if (c == '@' || c == '＠') {
            return if (prev == 0 || text[prev - 1].isWhitespace()) prev else -1
        }
        i = prev
    }
    return -1
}
