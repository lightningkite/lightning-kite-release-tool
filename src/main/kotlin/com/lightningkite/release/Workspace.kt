package com.lightningkite.release

import java.io.File
import java.io.FileWriter
import java.time.Duration
import java.time.Instant

/** A mistake by the person running the tool, or a failed build: reported as its message, without a stack trace. */
class UserError(message: String) : Exception(message)

/** A library repo.  [bucket] is where its releases go. */
class Repo(val name: String, val directory: File, val bucket: String) {
    /** The files that pin upstream catalogs. */
    val settingsFiles: List<File> get() = listOf("settings.gradle.kts", "buildSrc/settings.gradle.kts").map { directory.resolve(it) }.filter { it.exists() }
}

/**
 * The repos and tools as they are on this machine.  [home] is this project.  With [rehearsalBuckets],
 * `s3://<bucket>` is `<directory>/<bucket>`, and every build also resolves from there.
 */
class Workspace(
    val home: File,
    /** In release order: each depends only on the ones before it. */
    val repos: List<Repo>,
    /** Where the stack catalog and BOM go. */
    val stackBucket: String,
    val mavenLocal: File,
    val rehearsalBuckets: File?,
    /** Added to every Gradle run, e.g. `--offline`. */
    val gradleArguments: List<String>,
) {
    /** The Gradle project that publishes the stack catalog and BOM. */
    val stackProject: File = home.resolve("../lightning-kite-stack-catalog").normalize()
    val journal = Journal(home.resolve("build/lk-journal.json"))

    /** What the last command left to read: `gradle.log`, and `abi/<group>/<artifact>.diff` for each changed ABI. */
    val outputDirectory: File = home.resolve("build/lk-output").apply { deleteRecursively(); mkdirs() }
    private val gradleLog = outputDirectory.resolve("gradle.log")

    fun repo(name: String): Repo = repos.singleOrNull { it.name == name } ?: throw UserError("No repo `$name`; expected one of ${repos.joinToString { it.name }}")

    /** [forWriting] fails at once without credentials, so a release that can't upload stops before it starts. */
    fun open(bucket: String, forWriting: Boolean): MavenRepository {
        val name = bucket.removePrefix("s3://")
        return if (rehearsalBuckets == null) S3MavenRepository(name, forWriting) else DirectoryMavenRepository(rehearsalBuckets.resolve(name))
    }

    /**
     * Runs `./gradlew` in [directory], showing [step] and the running task as progress; throws when the build fails.
     * The compiler's warnings go to [problems].
     */
    fun gradle(directory: File, step: String, arguments: List<String>) {
        val rehearsal = rehearsalBuckets?.let { listOf("--init-script", home.resolve("rehearsal.init.gradle.kts").path, "-Dlk.rehearsalBuckets=$it") }.orEmpty()
        // Passed even when it's the default, so Gradle publishes exactly where the tool looks.
        val command = listOf("./gradlew", "--console=plain", "-Dmaven.repo.local=$mavenLocal") + gradleArguments + rehearsal + arguments
        val shown = "./gradlew ${arguments.joinToString(" ")}"
        log(Level.Verbose, dim("  $shown"))
        val start = Instant.now()
        val output = mutableListOf<String>()
        val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).start()
        gradleLog.appendText("\n=== ${directory.name}: $shown\n")
        FileWriter(gradleLog, true).use { file ->
            process.inputStream.bufferedReader().forEachLine { line ->
                file.appendLine(line)
                output += line
                if (level == Level.Debug) println(dim("    $line"))
                if (line.startsWith("> Task ")) {
                    val task = line.removePrefix("> Task ")
                    status(cyan("  … $step  $task  ${Duration.between(start, Instant.now()).short()}".take(100)))
                }
            }
        }
        val exit = process.waitFor()
        status("")
        output.filter { it.startsWith("w: ") }.forEach { problems += directory.name to it }
        if (exit == 0) {
            log(Level.Normal, "  ${green("✔")} $step ${dim("(${Duration.between(start, Instant.now()).short()})")}")
            return
        }

        // Claude: Gradle explains each failure between "* What went wrong:" and "* Try:".
        val explained = buildList {
            var inside = false
            for (line in output) {
                if (line == "* What went wrong:") inside = true
                else if (line.startsWith("* Try:")) inside = false
                else if (inside && line.isNotBlank()) add(line)
            }
        }
        val compiler = output.filter { it.startsWith("e: ") }
        val tests = output.filter { it.endsWith(" FAILED") }
        val details = (compiler.take(30) + listOfNotNull(if (compiler.size > 30) "… and ${compiler.size - 30} more compiler errors" else null) + tests + explained)
            .ifEmpty { output.takeLast(40) }
        throw UserError("${directory.name}: $step failed\n${details.joinToString("\n") { "  $it" }}\n\nCommand: $shown\nWhole output: $gradleLog")
    }
}

/** Runs a command, returning what it printed; throws when it fails. */
fun exec(directory: File, vararg command: String): String {
    val process = ProcessBuilder(*command).directory(directory).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    check(process.waitFor() == 0) { "`${command.joinToString(" ")}` failed in $directory:\n$output" }
    return output
}
