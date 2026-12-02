// SPDX-FileCopyrightText: 2026 Raman Gupta
// SPDX-License-Identifier: GPL-3.0-or-later

package com.gitvantage.git

import java.io.File
import java.nio.file.Files

/** One directory to register with the filesystem watcher, and whether to descend into it. */
data class WatchRoot(val path: String, val recursive: Boolean)

/**
 * A repo's top-level directories as they were when last asked about ([checked]), and which of them
 * git ignores without tracking anything inside ([ignored]) — the ones not worth watching.
 */
data class IgnoredDirs(val checked: Set<String>, val ignored: Set<String>) {
    companion object {
        val NONE = IgnoredDirs(emptySet(), emptySet())
    }
}

/**
 * Which directories of a repo are worth watching — everything except the ones git is ignoring.
 *
 * Registering a recursive watch walks the tree it covers: on Linux to add an inotify watch per
 * directory, on macOS to build the debouncer's file-id map. In a working repo almost every file on
 * disk is build output — 5,113 ignored of 5,209 on this project, essentially all in `build/` — and
 * every write a build makes there arrives as an event, which one field report measured at 97% of a
 * repo's events and half of all the app's rescans.
 *
 * Neither the watcher nor the library under it takes an exclusion list, so the pruning is expressed
 * as *what to register*: a shallow watch on the repo folder, which sees top-level files and the
 * arrival of a directory, plus a recursive watch on each top-level directory that isn't ignored.
 * `.git` is always among them — it is how commits, checkouts and fetches are noticed at all.
 *
 * That is several registrations where there used to be one, which was tried once and withdrawn:
 * every registration then created its own native watcher, an `inotify_init()` from a limit shared
 * with every other process on the machine, and 36 repos took 258 of 512 before the desktop warned
 * that file monitoring was about to fail. Since Nucleus 3.0.0 every registration on one watcher
 * shares its native watcher (NucleusFramework/Nucleus#571), so the count of registrations no longer
 * costs anything outside the app. `WatchRootsTest` pins that, against the watcher itself.
 *
 * Top level only. An ignored directory nested deeper — a `node_modules` under each package of a
 * monorepo — is still walked: finding those would mean descending the tree, the walk this exists
 * to avoid. The big offenders are top-level by convention.
 */
object WatchRoots {

    /**
     * The watch set for the repo at [repoPath], given what git said about its top-level
     * directories ([dirs], from [ignoredDirs]).
     *
     * One recursive watch when nothing is ignored, or the layout can't be read: there is nothing to
     * prune, and watching too much is only slow, where watching too little would be wrong.
     *
     * The directories are listed now rather than taken from [dirs], so one that appeared since git
     * was asked is watched rather than missed. Symlinks are left out, as the recursive watch this
     * replaces never followed them either.
     */
    fun forRepo(repoPath: String, dirs: IgnoredDirs): List<WatchRoot> {
        val whole = listOf(WatchRoot(repoPath, recursive = true))
        if (dirs.ignored.isEmpty()) return whole
        val children = File(repoPath).listFiles()
            ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) && it.name !in dirs.ignored }
            ?: return whole
        return listOf(WatchRoot(repoPath, recursive = false)) + children.map { WatchRoot(it.path, recursive = true) }
    }

    /**
     * Which of the top-level directories of the repo at [repoPath] git ignores and holds nothing
     * tracked in — the ones a write inside can't change what a scan finds.
     *
     * Asked of git rather than worked out here. `.gitignore` is a bigger specification than it looks
     * — negation, directory-only patterns, `core.excludesFile`, `.git/info/exclude` — and getting any
     * of it wrong would drop the events of a directory the user is working in. Names go as
     * arguments, not on stdin, because [Git] never writes to a child's stdin.
     *
     * Then `ls-files` over the ignored ones, because ignoring a directory doesn't untrack what was
     * committed there before, or force-added since: an `.idea/` with its shared run configurations
     * checked in is ignored and still has files whose edits `git status` reports.
     *
     * Any failure reads as nothing ignored, which costs a fuller watch and is never wrong. `.git` is
     * never asked about: its events are how commits, checkouts and fetches are noticed at all.
     */
    fun ignoredDirs(repoPath: String): IgnoredDirs {
        val dir = File(repoPath)
        val names = dir.listFiles()?.filter { it.isDirectory && it.name != ".git" }?.map { it.name }?.toSet()
            ?: return IgnoredDirs.NONE
        if (names.isEmpty()) return IgnoredDirs(names, emptySet())
        // check-ignore exits 1 when nothing matched, which [Git.read] reads as "". It takes `-z` only
        // with `--stdin`, so a name git still quotes after quotePath (a quote, a newline) fails the
        // `in names` filter and stays watched — the safe way to be wrong.
        val ignored = Git.read(dir, "-c", "core.quotePath=false", "check-ignore", *names.toTypedArray())
            .lineSequence()
            .map { it.trimEnd('/') }
            .filter { it in names }
            .toSet()
        if (ignored.isEmpty()) return IgnoredDirs(names, ignored)
        val tracked = Git.readOrNull(dir, "ls-files", "-z", "--", *ignored.map { "$it/" }.toTypedArray())
            ?.split('\u0000')?.map { it.substringBefore('/') }?.toSet()
            ?: return IgnoredDirs(names, emptySet())
        return IgnoredDirs(names, ignored - tracked)
    }
}
