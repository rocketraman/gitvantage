// SPDX-FileCopyrightText: 2026 Raman Gupta
// SPDX-License-Identifier: GPL-3.0-or-later

package com.gitvantage.git

import de.infix.testBalloon.framework.core.testSuite
import dev.nucleusframework.fswatcher.FsWatchers
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a repo's watch set is: the code and `.git` watched, the build output beside them not.
 *
 * The failure worth guarding against is watching too little — a directory left out here stops
 * refreshing the repo when the user edits it. Watching too much only costs a walk.
 */
val RepoWatchRoots by testSuite {
    testFixture { Sandbox() } asContextForEach {

        test("an ignored build directory is left out; the code and .git are watched recursively") {
            val work = repo()
            commit(work, ".gitignore", "build/\n", "ignore build output")
            listOf("build/classes", "src/main", "docs").forEach { File(work, it).mkdirs() }

            val roots = WatchRoots.forRepo(work.path, WatchRoots.ignoredDirs(work.path))

            // Shallow at the top: top-level files, and the arrival of a directory that needs a watch.
            assert(WatchRoot(work.path, recursive = false) in roots) { "roots: $roots" }
            val recursive = roots.filter { it.recursive }.map { File(it.path).name }.toSet()
            assert(recursive == setOf(".git", "src", "docs")) { "recursive: $recursive" }
        }

        test("with nothing ignored it is one recursive watch on the repo, as before") {
            val work = repo()
            File(work, "src/main").mkdirs()

            assert(WatchRoots.forRepo(work.path, WatchRoots.ignoredDirs(work.path)) == listOf(WatchRoot(work.path, true)))
        }

        test("an ignored directory with tracked files in it is still watched") {
            val work = repo()
            commit(work, ".gitignore", ".idea/\nbuild/\n", "ignore the IDE and the build")
            File(work, "build").mkdirs()
            File(work, ".idea").mkdirs()
            File(work, ".idea/runConfig.xml").writeText("<shared/>")
            git(work, "add", "-f", ".idea/runConfig.xml")
            git(work, "commit", "-q", "-m", "share a run configuration")

            val roots = WatchRoots.forRepo(work.path, WatchRoots.ignoredDirs(work.path))

            assert(WatchRoot(File(work, ".idea").path, recursive = true) in roots) { "roots: $roots" }
        }

        test("a directory that appeared after git was asked is watched, not missed") {
            val work = repo()
            commit(work, ".gitignore", "build/\n", "ignore build output")
            File(work, "build").mkdirs()
            val dirs = WatchRoots.ignoredDirs(work.path)
            File(work, "app").mkdirs()

            assert(WatchRoot(File(work, "app").path, recursive = true) in WatchRoots.forRepo(work.path, dirs))
        }

        test("a symlinked directory is not followed, as the recursive watch never did") {
            val work = repo()
            commit(work, ".gitignore", "build/\n", "ignore build output")
            File(work, "build").mkdirs()
            val elsewhere = File(root, "elsewhere").apply { mkdirs() }
            Files.createSymbolicLink(File(work, "linked").toPath(), elsewhere.toPath())

            val roots = WatchRoots.forRepo(work.path, WatchRoots.ignoredDirs(work.path))

            assert(roots.none { File(it.path).name == "linked" }) { "roots: $roots" }
        }

        test("a folder that isn't a repo still yields a watchable root") {
            // Registration happens before any scan proves the path is a repo, so this must not
            // depend on git succeeding.
            val gone = File(root, "not-here")
            assert(WatchRoots.forRepo(gone.path, WatchRoots.ignoredDirs(gone.path)) == listOf(WatchRoot(gone.path, true)))
        }
    }
}

/**
 * What a pruned watch set costs outside the app: one inotify instance per watcher, however many
 * registrations it holds.
 *
 * This is a resource test, and it exists because getting it wrong did real damage. When every
 * registration was its own native watcher, splitting each repo's watch by top-level directory took
 * 36 repos from 36 inotify instances to 258 of a machine-wide 512, and the desktop warned that file
 * monitoring was about to fail — for everything, not only this app. Nucleus 3.0.0 shares one native
 * watcher across registrations (NucleusFramework/Nucleus#571), which is what [WatchRoots] relies on;
 * this pins it against the watcher itself, so an upgrade that loses it fails here and not on a
 * user's desktop. Linux only: the instances are read from `/proc/self/fd`.
 */
val WatchInstanceCost by testSuite {
    testFixture { Sandbox() } asContextForEach {

        test("many registrations on one watcher cost a single inotify instance") {
            val fds = File("/proc/self/fd")
            if (!fds.isDirectory || !runCatching { FsWatchers.isSupported() }.getOrDefault(false)) return@test
            fun inotifyInstances() = fds.listFiles().orEmpty().count {
                runCatching { Files.readSymbolicLink(it.toPath()).toString() }.getOrNull() == "anon_inode:inotify"
            }

            val dirs = (1..12).map { File(root, "dir-$it").apply { mkdirs() } }
            val before = inotifyInstances()
            val w = FsWatchers.create()
            try {
                dirs.forEach { w.watch(Path.of(it.path), true, it.name) }
                val added = inotifyInstances() - before
                assert(added <= 1) { "${dirs.size} registrations took $added inotify instances — see this suite's doc" }
            } finally {
                runCatching { w.close() }
            }
        }
    }
}

/**
 * Which top-level directories a repo can leave unwatched.
 *
 * The failure worth guarding against is listing too much: a directory listed here stops refreshing
 * the repo, so one the user edits tracked files in must never appear, however git's ignore rules
 * read. Listing too little only costs a walk.
 */
val RepoIgnoredDirs by testSuite {
    testFixture { Sandbox() } asContextForEach {

        test("an ignored build directory is listed, and source directories are not") {
            val work = repo()
            commit(work, ".gitignore", "build/\nnode_modules\n", "ignore output")
            listOf("build/classes", "node_modules/x", "src/main").forEach { File(work, it).mkdirs() }

            val dirs = WatchRoots.ignoredDirs(work.path)

            assert(dirs.ignored == setOf("build", "node_modules")) { "ignored: ${dirs.ignored}" }
            assert(dirs.checked == setOf("build", "node_modules", "src")) { "checked: ${dirs.checked}" }
        }

        test("an ignored directory with tracked files in it is not listed — their edits still count") {
            val work = repo()
            commit(work, ".gitignore", ".idea/\n", "ignore the IDE")
            File(work, ".idea").mkdirs()
            File(work, ".idea/runConfig.xml").writeText("<shared/>")
            git(work, "add", "-f", ".idea/runConfig.xml")
            git(work, "commit", "-q", "-m", "share a run configuration")

            assert(WatchRoots.ignoredDirs(work.path).ignored.isEmpty())
        }

        test(".git is never asked about, so its events always count") {
            val work = repo()
            commit(work, ".gitignore", ".git\n", "a rule that names .git")

            assert(".git" !in WatchRoots.ignoredDirs(work.path).checked)
        }

        test("a folder that isn't a repo ignores nothing") {
            val plain = File(root, "plain").apply { File(this, "build").mkdirs() }
            assert(WatchRoots.ignoredDirs(plain.path).ignored.isEmpty())
        }
    }
}
