package com.lightningkite.release

import java.io.File
import java.time.Duration
import java.time.Instant

/** How much the tool prints, chosen with `--quiet`, `--verbose` or `--debug`. */
enum class Level {
    /** Failures, warnings' count and the final summary. */
    Quiet,

    /** Also each repo, each module's new version and why, and each step as it runs. */
    Normal,

    /** Also each Gradle command. */
    Verbose,

    /** Also Gradle's whole output and the time each step of the tool took. */
    Debug,
}

var level = Level.Normal

// Claude: the `lk` script sets LK_COLOR, because a JVM can't reliably tell whether stdout is a terminal.
/** Whether stdout is a terminal that understands colors and redrawing a line. */
val terminal = System.getenv("LK_COLOR") == "1" && System.getenv("NO_COLOR") == null

private fun ansi(code: String, text: String) = if (terminal) "\u001b[${code}m$text\u001b[0m" else text
fun bold(text: String) = ansi("1", text)
fun dim(text: String) = ansi("2", text)
fun red(text: String) = ansi("31", text)
fun green(text: String) = ansi("32", text)
fun yellow(text: String) = ansi("33", text)
fun cyan(text: String) = ansi("36", text)
fun magenta(text: String) = ansi("35", text)

/** A bold white-on-color label, such as ` RELEASED ` on green. */
fun badge(text: String, background: Int) = ansi("1;97;${background}", " $text ")

/** Prints [text] when the chosen level is [atLeast] or more. */
fun log(atLeast: Level, text: String) {
    if (level >= atLeast) println(text)
}

/** Replaces the last line with [text], for progress that doesn't need to stay on screen.  Empty [text] clears it. */
fun status(text: String) {
    if (terminal && level == Level.Normal) print("\r\u001b[2K$text")
}

/** The warnings of this run: where each came from (`lk`, or the repo whose build printed it) and its text. */
val problems = mutableListOf<Pair<String, String>>()

/** Prints a warning of the tool's own and keeps it for the problems report. */
fun warn(text: String) {
    problems += "lk" to text
    log(Level.Normal, yellow("⚠ $text"))
}

/** Writes [problems] to [file], grouped by where they came from. */
fun writeProblemsReport(file: File) {
    file.parentFile.mkdirs()
    file.writeText(buildString {
        appendLine("lk problems report, ${Instant.now()}")
        for ((source, texts) in problems.distinct().groupBy({ it.first }, { it.second })) {
            appendLine()
            appendLine("== $source (${texts.size})")
            texts.forEach { appendLine(it) }
        }
    })
}

private val processStart: Instant = ProcessHandle.current().info().startInstant().get()
private var lastLap: Instant = processStart

/** `1m 05s`, or `42s`. */
fun Duration.short(): String = if (toMinutes() > 0) "%dm %02ds".format(toMinutes(), toSecondsPart()) else "${toSeconds()}s"

fun sinceStart(): Duration = Duration.between(processStart, Instant.now())

/** At [Level.Debug], prints [label] to stderr with the time since the previous lap and since the process started. */
fun lap(label: String) {
    if (level < Level.Debug) return
    val now = Instant.now()
    System.err.println(dim("⏱ %6d ms  (at %6d ms)  %s".format(Duration.between(lastLap, now).toMillis(), Duration.between(processStart, now).toMillis(), label)))
    lastLap = now
}
