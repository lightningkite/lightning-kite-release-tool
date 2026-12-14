package com.lightningkite.release

/** Added by Kotlin's `abiValidation()` to JVM and Multiplatform modules alike; writes `build/kotlin/abi`. */
const val abiDumpTask = "internalDumpKotlinAbi"

/** The module's ABI dumps as [abiDumpTask] left them, concatenated in path order, each under a `# <path>` header. */
fun readAbiDump(module: Module): String {
    val directory = module.directory.resolve("build/kotlin/abi")
    val dumps = directory.walkTopDown().filter { it.isFile && it.extension == "api" }.sortedBy { it.relativeTo(directory).invariantSeparatorsPath }.toList()
    check(dumps.isNotEmpty()) { "${module.gradlePath} has no ABI dump in $directory; is `abiValidation()` on in its build script?" }
    return dumps.joinToString("") { "# ${it.relativeTo(directory).invariantSeparatorsPath}\n${it.readText()}\n" }
}

/** Publishes `stack-catalog` and `stack-bom` at [version] from [merged], running [tasks] in the stack project. */
fun publishStackProject(workspace: Workspace, step: String, merged: Catalog, version: String, tasks: List<String>) {
    val build = workspace.stackProject.resolve("build").apply { mkdirs() }
    // The catalog names its own BOM, so an app has one version to change.
    build.resolve("stack.versions.toml").writeText(merged.copy(libraries = merged.libraries + ("stack-bom" to Catalog.Library(stackBom, version))).toToml())
    build.resolve("stack-bom.txt").writeText(merged.versions().entries.joinToString("\n") { (coordinate, moduleVersion) -> "$coordinate:$moduleVersion" })
    workspace.gradle(workspace.stackProject, step, tasks + "-PstackVersion=$version")
}

/** What is known about a module before anything is decided. */
private class ModuleState(val module: Module, val last: Release?, val inputsHash: String) {
    /** The bump of a module whose own inputs changed depends on its ABI, which only a build can tell. */
    val ownInputsChanged: Boolean get() = last != null && last.record.inputsHash != inputsHash
}

/**
 * What a run does with a module.  [decision] is null when it is unchanged since its last release.  [abi] is null
 * when its own inputs are unchanged.
 */
private class Planned(val state: ModuleState, val decision: Decision?, val abi: AbiDiff?) {
    val module: Module get() = state.module

    /** The version everything else should now use. */
    val version: Version get() = decision?.version ?: checkNotNull(state.last).version
}

/**
 * One `lk release --public` or `lk plan`.  [rebuild] holds repo names, module artifacts, coordinates or Gradle
 * paths to release although unchanged.  [only] holds the names of the repos to release, or is empty for all of
 * them.  [dropTargets] lets a release go out without a target its last release had.  [planOnly] prints what a
 * release would do and leaves nothing edited or published.
 */
class PublicRelease(
    private val workspace: Workspace,
    private val tests: Boolean,
    private val rebuild: Set<String>,
    private val only: Set<String>,
    private val dropTargets: Boolean,
    private val planOnly: Boolean,
) {
    private val journal = workspace.journal

    // What the run learns as it walks the repos, so a later repo sees what the earlier ones just released.
    private val buckets = mutableMapOf<String, MavenRepository>()
    private val current = mutableMapOf<Coordinate, Version>()
    private val releaseRecords = mutableMapOf<Coordinate, ReleaseRecord>()
    private val publicCatalogs = mutableMapOf<String, List<String>>()
    private val committed = mutableListOf<String>()
    /** What was released, or in a plan would be, by repo, for the summary at the end. */
    private val summary = mutableMapOf<String, List<Planned>>()
    private var stackVersion: String? = null
    /** In a plan, the repos walked so far that would release. */
    private val unreleasedRepos = mutableSetOf<String>()
    /** Each repo walked so far, with every repo it builds on, directly or not. */
    private val upstreams = mutableMapOf<String, Set<String>>()

    fun release() {
        journal.restore()
        lap("restored the journal")
        val converted = workspace.repos.map { it to discoverModules(it.directory) }.filter { (_, modules) -> modules.isNotEmpty() }
        lap("found modules")
        val unknown = rebuild.filter { name -> converted.none { (repo, modules) -> repo.name == name || modules.any { it.isNamed(name) } } }
        if (unknown.isNotEmpty()) throw UserError("--rebuild: there is no repo or module named ${unknown.joinToString()}")
        val unknownOnly = only.filter { name -> converted.none { (repo, _) -> repo.name == name } }
        if (unknownOnly.isNotEmpty()) throw UserError("--only: there is no repo named ${unknownOnly.joinToString()}")
        val selected = converted.filter { (repo, _) -> only.isEmpty() || repo.name in only }
        // Repos after the last selected one can't affect it, so they aren't even planned.
        val walked = converted.take(converted.indexOf(selected.last()) + 1)
        if (!planOnly) for ((repo, _) in selected) {
            if (exec(repo.directory, "git", "status", "--porcelain").isNotEmpty()) throw UserError("${repo.name}: commit or stash your changes before a public release")
        }

        // Opened together and first, so a release that can't write to a later repo's bucket fails before it starts.
        val writtenBuckets = selected.map { (repo, _) -> repo.bucket } + (if (only.isEmpty()) listOf(workspace.stackBucket) else listOf())
        for (bucket in (workspace.repos.map { it.bucket } + workspace.stackBucket).distinct()) {
            buckets[bucket] = workspace.open(bucket, forWriting = !planOnly && bucket in writtenBuckets)
            lap("opened $bucket")
        }
        try {
            var anythingToRelease = false
            for ((index, entry) in walked.withIndex()) {
                val (repo, modules) = entry
                log(Level.Normal, "\n${bold(cyan("▸ ${repo.name}"))} ${dim("(${index + 1}/${walked.size})")}")
                try {
                    val planned = plan(repo, modules)
                    if (planOnly && planned.any { it.decision != null }) summary[repo.name] = planned.filter { it.decision != null }
                    if (planned.any { it.decision != null }) anythingToRelease = true
                    if (planOnly && planned.any { it.decision != null }) unreleasedRepos += repo.name
                    for (module in planned) {
                        current[module.module.coordinate] = module.version
                        module.state.last?.let { releaseRecords[module.module.coordinate] = it.record }
                    }
                    val catalogMissing = latestCatalog(publicCatalogs.getValue(repo.name)) == null
                    if ((repo to modules) !in selected) {
                        // A selected repo may build on it, and would go out against something unreleased.
                        if (planned.any { it.decision != null } || catalogMissing) throw UserError("--only: ${repo.name} has changes to release first; add it to --only")
                        continue
                    }
                    if (!planOnly && (planned.any { it.decision != null } || catalogMissing)) {
                        execute(repo, planned)
                        anythingToRelease = true
                    }
                } finally {
                    // Puts back every version line and pin this repo's step edited, unless a release committed them.
                    journal.restore()
                }
            }
            // Repos that weren't walked may be built against an older major of what this run released, which
            // publishStack can't see.
            if (only.isNotEmpty()) log(Level.Normal, "\nstack: not published with --only; a run without it publishes it")
            else if (!planOnly) publishStack()
            printSummary(anythingToRelease)
        } finally {
            buckets.values.forEach { it.close() }
            lap("closed buckets")
        }
    }

    /** Decides what happens to each module of a repo and prints it.  Edits pins (journaled) and may run Gradle for ABI dumps. */
    private fun plan(repo: Repo, modules: List<Module>): List<Planned> {
        val bucket = buckets.getValue(repo.bucket)
        val last = lastReleases(bucket, modules)
        lap("${repo.name}: read the last releases of ${modules.size} modules")
        val hashes = modules.associateWith { inputsHash(it.directory) }
        lap("${repo.name}: hashed inputs")
        val states = modules.map { module -> ModuleState(module, last[module.coordinate], hashes.getValue(module)) }
        val thirdParty = repo.directory.resolve("gradle/libs.versions.toml").takeIf { it.exists() }?.let { Catalog.parse(it.readText()).versions() }.orEmpty()
        publicCatalogs[repo.name] = bucket.read("${catalogDirectory(repo.name)}/maven-metadata.xml")?.let { mavenMetadataVersions(it) }.orEmpty()
        lap("${repo.name}: read catalog versions")

        // Every pin moves to the upstream's latest catalog before anything is built, so source that already uses
        // what an upstream released earlier in this run compiles: a new minor just as much as a new major.
        for (settings in repo.settingsFiles) {
            val text = settings.readText()
            journal.edit(settings, withPins(text, pins(text).mapValues { (upstream, pinned) -> latestCatalog(publicCatalogs[upstream].orEmpty()) ?: pinned }))
        }

        val changed = states.filter { it.ownInputsChanged }
        // A plan releases nothing, so source that already uses an upstream's unreleased changes compiles only
        // against that upstream's source.  Only its own upstreams: each included build costs heap.
        val pinned = repo.settingsFiles.flatMap { pins(it.readText()).keys }
        upstreams[repo.name] = pinned.flatMap { upstreams[it].orEmpty() + it }.toSet()
        val included = upstreams.getValue(repo.name).filter { it in unreleasedRepos }
        // The repos' own heaps are sized for building alone; the metawork composite needs this much too.
        val upstreamSources = if (included.isEmpty()) listOf() else
            listOf("-Dorg.gradle.jvmargs=-Xmx6144m -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8") +
                included.flatMap { listOf("--include-build", workspace.repo(it).directory.path) }
        if (changed.isNotEmpty()) workspace.gradle(repo.directory, "ABI dump of ${changed.size} changed modules", changed.map { it.module.task(abiDumpTask) } + upstreamSources)
        fun abiPath(state: ModuleState) = "${state.module.mavenPath(checkNotNull(state.last).version.toString())}-abi.txt"
        val previousAbi = bucket.readAll(changed.map { abiPath(it) })
        val abiDiffs = changed.associate { state ->
            val previous = checkNotNull(previousAbi.getValue(abiPath(state))) { "${abiPath(state)} is missing" }
            state.module.coordinate to abiDiff(previous, readAbiDump(state.module), state.module.experimentalTargets)
        }
        fun abiDiffFile(module: Module) = workspace.outputDirectory.resolve("abi/${module.group}/${module.artifact}.diff")
        for (state in changed) {
            val diff = abiDiffs.getValue(state.module.coordinate)
            if (diff.change != AbiChange.None) abiDiffFile(state.module).apply { parentFile.mkdirs() }.writeText(diff.render())
        }

        if (changed.isNotEmpty()) lap("${repo.name}: compared the ABI of ${changed.size} modules")
        fun rebuildRequested(module: Module) = rebuild.any { it == repo.name || module.isNamed(it) }
        val siblings = states.associateBy { it.module.coordinate }
        val decisions = mutableMapOf<Coordinate, Decision?>()
        fun currentVersion(dependency: Coordinate): String? {
            val sibling = siblings[dependency] ?: return current[dependency]?.toString() ?: thirdParty[dependency]
            if (dependency !in decisions) {
                decisions[dependency] = decide(
                    written = sibling.module.written,
                    lastRelease = sibling.last,
                    abi = abiDiffs[dependency]?.change,
                    // Recursing here is what cascades a major through sibling modules in dependency order.
                    currentVersion = ::currentVersion,
                    rebuild = rebuildRequested(sibling.module),
                )
            }
            return (decisions[dependency]?.version ?: checkNotNull(sibling.last).version).toString()
        }
        states.forEach { currentVersion(it.module.coordinate) }
        val planned = states.map { Planned(it, decisions[it.module.coordinate], abiDiffs[it.module.coordinate]) }

        for (module in planned) {
            val decision = module.decision ?: continue
            val last = module.state.last?.version
            val to = colorOf(last?.let { module.version.bumpFrom(it) })(module.version.toString())
            log(Level.Normal, "  ${module.module.coordinate} ${last ?: "(new)"} → $to: ${decision.causes.joinToString("; ") { it.text }}")
            val diff = module.abi
            if (diff != null && diff.change != AbiChange.None) log(Level.Normal, dim("    ${diff.summary()}: ${abiDiffFile(module.module)}"))
        }
        if (planned.all { it.decision == null }) log(Level.Normal, dim("  unchanged"))
        val buildLogicHash = buildLogicHash(repo.directory)
        val olderBuildLogic = planned.filter { it.decision == null && it.state.last?.record?.buildLogicHash != buildLogicHash }
        if (planOnly && olderBuildLogic.isNotEmpty()) {
            warn("${repo.name}: built with older build logic: ${olderBuildLogic.joinToString { it.module.artifact }}; `--rebuild` releases them anyway")
        }
        return planned
    }

    /** Builds and publishes what [plan] decided. */
    private fun execute(repo: Repo, planned: List<Planned>) {
        val toPublish = planned.filter { it.decision != null }
        for (module in toPublish) journal.edit(module.module.propertiesFile, withVersion(module.module.propertiesFile.readText(), module.version.toString()))
        val catalogs = publicCatalogs.getValue(repo.name)
        val catalogVersion = when {
            // Also when no module moved: an older version of this tool released modules without their catalog.
            latestCatalog(catalogs) == null -> Version.epoch(1).toString()
            else -> {
                val bump = catalogBump(
                    previous = planned.mapNotNull { module -> module.state.last?.let { module.module.coordinate to it.version.toString() } }.toMap(),
                    next = planned.associate { it.module.coordinate to it.version.toString() },
                )
                nextCatalogVersion(catalogs, checkNotNull(bump) { "${repo.name} releases modules, yet none of its versions moved" }).toString()
            }
        }

        val staging = repo.directory.resolve("build/staging-repo").apply { deleteRecursively() }
        val step = "${if (tests) "Tests and build" else "Build"} of ${toPublish.size} modules"
        workspace.gradle(repo.directory, step, buildList {
            // What the rolling deploy before this tool ran: the `test` task of JVM modules.  Kotlin Multiplatform
            // modules have no task of that name, and their tests (browser, simulator) were never part of a release.
            if (tests) for (module in toPublish) if (module.module.directory.resolve("src/test").isDirectory) add(module.module.task("test"))
            for (module in toPublish) {
                add(module.module.task("publishAllPublicationsToStagingRepository"))
                add(module.module.task(abiDumpTask))
            }
            add(":publishCatalogPublicationToStagingRepository")
            add("-PcatalogVersion=$catalogVersion")
        })

        // A target that can't be built here (iOS off a Mac) is silently left out of the publication, and apps
        // that use it then can't resolve the module at all.
        if (!dropTargets) {
            val released = toPublish.filter { it.state.last != null }
            fun lastMetadata(module: Planned) = "${module.module.mavenPath(checkNotNull(module.state.last).version.toString())}.module"
            val before = buckets.getValue(repo.bucket).readAll(released.map { lastMetadata(it) })
            val lost = released.mapNotNull { module ->
                val previous = checkNotNull(before.getValue(lastMetadata(module))) { "${lastMetadata(module)} is missing" }
                val staged = staging.resolve("${module.module.mavenPath(module.version.toString())}.module").readText()
                val missing = publishedTargets(previous) - publishedTargets(staged)
                if (missing.isEmpty()) null
                else "  ${module.module.coordinate} ${module.version} has no ${missing.sorted().joinToString()}, which ${checkNotNull(module.state.last).version} had"
            }
            if (lost.isNotEmpty()) throw UserError(
                "${repo.name}: not released, because this build lacks targets the last release had:\n${lost.joinToString("\n")}\n" +
                    "Release from a machine that builds them (iOS needs a Mac).  If they were removed on purpose, add --dropTargets."
            )
        }
        // So the machine that released can build against it straight away.  Only after the check: builds here
        // resolve mavenLocal first, so a refused release left there would shadow the real one for good.
        workspace.gradle(repo.directory, "Publish to mavenLocal", toPublish.map { it.module.task("publishToMavenLocal") } + ":publishCatalogPublicationToMavenLocal" + "-PcatalogVersion=$catalogVersion")

        // Hashed again because this release may have moved pins, which are part of the build logic.
        val buildLogicHash = buildLogicHash(repo.directory)
        val records = toPublish.associateWith { module ->
            ReleaseRecord(module.state.inputsHash, buildLogicHash, gitCommit = null, publishedDependencies(staging, module.module, module.version.toString()))
        }
        fun recordFiles(gitCommit: String) = records.flatMap { (module, record) ->
            val path = module.module.mavenPath(module.version.toString())
            listOf("$path-release.properties" to record.copy(gitCommit = gitCommit).render(), "$path-abi.txt" to readAbiDump(module.module))
        }.toMap()
        val released = toPublish.map { "${it.module.artifact} ${it.version}" }

        // The very first release goes out at the versions already written, so it may edit nothing.
        if (journal.edited.isNotEmpty()) {
            exec(repo.directory, "git", "add", *journal.edited.map { it.path }.toTypedArray())
            exec(repo.directory, "git", "commit", "-m", if (released.size <= 3) "Release ${released.joinToString()}" else "Release ${released.size} modules\n\n${released.joinToString("\n")}")
            journal.keep()
            committed += repo.name
        }
        val commit = exec(repo.directory, "git", "rev-parse", "HEAD")
        status(cyan("  … Uploading ${released.size} modules to ${repo.bucket}"))
        val bucket = buckets.getValue(repo.bucket)
        bucket.uploadStaged(staging)
        // Last, so a record only exists for a release whose files are all uploaded.
        bucket.put(recordFiles(commit))
        status("")
        publicCatalogs[repo.name] = catalogs + catalogVersion
        if (toPublish.isNotEmpty()) summary[repo.name] = toPublish
        log(Level.Normal, "${green("✔")} ${repo.name}: released ${released.joinToString().ifEmpty { "no modules" }}, and ${repo.name}-catalog $catalogVersion")
        for ((module, record) in records) releaseRecords[module.module.coordinate] = record
        lap("${repo.name}: published")
    }

    /**
     * Prints every version change of the run under a banner that says how the run ended.  A module released only
     * because modules it depends on were is drawn as a branch under the first of them; every other module is a
     * root, listed under its repo with what caused its major.
     */
    private fun printSummary(anythingToRelease: Boolean) {
        val modules = summary.values.sumOf { it.size }
        val headline = when {
            !anythingToRelease -> "${badge("UP TO DATE", 42)} Nothing to release."
            planOnly -> "${badge("PLAN", 44)} Would release $modules modules in ${summary.size} repos."
            else -> "${badge("RELEASED", 42)} $modules modules in ${summary.size} repos."
        }
        log(Level.Quiet, "\n$headline ${dim("(${sinceStart().short()})")}")

        val repoOf = summary.flatMap { (repo, planned) -> planned.map { it.module.coordinate to repo } }.toMap()
        fun causes(module: Planned) = checkNotNull(module.decision).causes
        /** The dependency that caused [module]'s biggest bump, when every cause is a dependency released in this run. */
        fun parent(module: Planned): Coordinate? {
            val causes = causes(module)
            if (causes.isEmpty() || causes.any { it.dependency == null || it.dependency !in repoOf }) return null
            return causes.maxBy { it.bump }.dependency
        }
        val children = summary.values.flatten().groupBy { parent(it) }

        fun line(module: Planned, parentRepo: String?): String {
            val last = module.state.last?.version
            val bump = last?.let { module.version.bumpFrom(it) }
            val label = when (bump) {
                null -> "new  "
                Bump.Major -> "MAJOR"
                Bump.Minor -> "minor"
                Bump.Patch -> "patch"
            }
            val color = colorOf(bump)
            val repo = repoOf.getValue(module.module.coordinate)
            val elsewhere = if (parentRepo != null && parentRepo != repo) dim(" ($repo)") else ""
            return "${color(label)}  ${module.module.artifact}$elsewhere  ${dim(last?.toString() ?: "")} → ${color(module.version.toString())}"
        }
        fun printBranches(coordinate: Coordinate, indent: String) {
            val branches = children[coordinate].orEmpty()
            for ((index, child) in branches.withIndex()) {
                val lastBranch = index == branches.lastIndex
                val others = causes(child).mapNotNull { it.dependency }.distinct() - coordinate
                val also = if (others.isEmpty()) "" else dim("  also ${others.joinToString { it.substringAfter(':') }}")
                log(Level.Quiet, "$indent${dim(if (lastBranch) "└─ " else "├─ ")}${line(child, repoOf.getValue(coordinate))}$also")
                printBranches(child.module.coordinate, indent + dim(if (lastBranch) "   " else "│  "))
            }
        }

        for ((repo, planned) in summary) {
            val roots = planned.filter { parent(it) == null }
            if (roots.isEmpty()) continue
            log(Level.Quiet, "\n  ${bold(repo)}")
            for (root in roots) {
                log(Level.Quiet, "    ${line(root, parentRepo = null)}")
                val bar = dim(if (children[root.module.coordinate].isNullOrEmpty()) " " else "│")
                val last = root.state.last?.version
                if (last != null && root.version.bumpFrom(last) == Bump.Major) {
                    // Claude: a hand-written major has only the cause "written but not released", which is the major one.
                    for (cause in causes(root).filter { it.bump == Bump.Major }) log(Level.Quiet, "    $bar      ${red("↳")} ${cause.text}")
                    val abi = root.abi
                    if (abi != null && abi.change == AbiChange.Broken) log(Level.Quiet, "    $bar        ${dim(abi.summary())}")
                }
                printBranches(root.module.coordinate, "    ")
            }
        }
        stackVersion?.let { log(Level.Quiet, "\n  ${bold("stack-catalog")} ${green(it)}  ${dim("put this version into the apps' settings.gradle.kts")}") }
        if (committed.isNotEmpty()) log(Level.Quiet, "\n  Release commits to push: ${bold(committed.joinToString())}")
    }

    /** Each module's newest release that has a release record, read in as few round trips as possible. */
    private fun lastReleases(bucket: MavenRepository, modules: List<Module>): Map<Coordinate, Release> {
        val metadata = bucket.readAll(modules.map { "${it.mavenDirectory}/maven-metadata.xml" })
        // Versions below epoch 1 predate this tool and have no records.
        val candidates = modules.associateWith { module ->
            metadata.getValue("${module.mavenDirectory}/maven-metadata.xml")?.let { mavenMetadataVersions(it) }.orEmpty()
                .mapNotNull { Version.parseOrNull(it) }.filter { it >= Version.epoch(1) }.sortedDescending().toMutableList()
        }
        val found = mutableMapOf<Coordinate, Release>()
        // A version listed without a record is an upload that failed part-way; the release before it still counts.
        while (true) {
            val asking = candidates.filter { (module, versions) -> module.coordinate !in found && versions.isNotEmpty() }
                .map { (module, versions) -> module to versions.removeFirst() }
            if (asking.isEmpty()) return found
            fun recordPath(module: Module, version: Version) = "${module.mavenPath(version.toString())}-release.properties"
            val answers = bucket.readAll(asking.map { (module, version) -> recordPath(module, version) })
            for ((module, version) in asking) answers.getValue(recordPath(module, version))?.let {
                found[module.coordinate] = Release(version, ReleaseRecord.parse(it))
            }
        }
    }

    /**
     * Publishes `com.lightningkite:stack-catalog` and `stack-bom` from every repo's latest catalog, unless nothing in
     * them moved, and only when no module still depends on an older major of another: apps must never see a
     * half-finished cascade.
     */
    private fun publishStack() {
        val bucket = buckets.getValue(workspace.stackBucket)
        val merged = mergeCatalogs(workspace.repos.map { repo ->
            val version = latestCatalog(publicCatalogs[repo.name].orEmpty())
                ?: return warn("stack: ${repo.name} has no released catalog yet, so no stack catalog")
            val file = catalogFile(repo.name, version)
            Catalog.parse(checkNotNull(buckets.getValue(repo.bucket).read(file)) { "$file is missing" })
        })
        val stale = releaseRecords.filterValues { record -> dependencyCauses(record) { current[it]?.toString() }.isNotEmpty() }
        if (stale.isNotEmpty()) return warn("stack: not published; still built against older majors: ${stale.keys.joinToString()}")

        val published = bucket.read("$stackCatalogDirectory/maven-metadata.xml")?.let { mavenMetadataVersions(it) }.orEmpty()
        val previous = latestCatalog(published)?.let { bucket.read(stackCatalogFile(it)) }
        lap("stack: read the catalogs")
        // The stack catalog's version follows what moved in it, by the same rules as a module's.
        val bump = catalogBump(previous = previous?.let { Catalog.parse(it).versions() - stackBom }.orEmpty(), next = merged.versions())
            ?: return
        val version = nextCatalogVersion(published, bump).toString()
        val staging = workspace.stackProject.resolve("build/staging-repo").apply { deleteRecursively() }
        // Also into mavenLocal, so the machine that released can build against it straight away.
        log(Level.Normal, "\n${bold(cyan("▸ stack"))}")
        publishStackProject(workspace, "Build of stack-catalog and stack-bom", merged, version, listOf("publishAllPublicationsToStagingRepository", "publishToMavenLocal"))
        status(cyan("  … Uploading stack-catalog and stack-bom"))
        bucket.uploadStaged(staging)
        status("")
        stackVersion = version
        log(Level.Normal, "${green("✔")} stack: published stack-catalog and stack-bom $version")
        lap("stack: published")
    }
}

/** Red for a major, yellow for a minor, green for a patch, magenta for a module released for the first time. */
fun colorOf(bump: Bump?): (String) -> String = when (bump) {
    null -> ::magenta
    Bump.Major -> ::red
    Bump.Minor -> ::yellow
    Bump.Patch -> ::green
}
