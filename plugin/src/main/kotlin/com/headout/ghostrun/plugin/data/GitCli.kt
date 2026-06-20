package com.headout.ghostrun.plugin.data

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Minimal Git CLI wrapper (no git4idea dependency). Runs `git` in a working directory and returns
 * trimmed stdout, or null on any failure. Used by the source-version guard.
 */
object GitCli {

    fun head(workdir: File): String? = run(workdir, "rev-parse", "HEAD")

    fun isWorkingTreeDirty(workdir: File): Boolean =
        !run(workdir, "status", "--porcelain").isNullOrBlank()

    /** Stash uncommitted changes (guard before a checkout). Returns true on success. */
    fun stash(workdir: File, message: String): Boolean =
        run(workdir, "stash", "push", "-u", "-m", message) != null

    fun checkout(workdir: File, ref: String): Boolean =
        run(workdir, "checkout", ref) != null

    fun run(workdir: File, vararg args: String): String? = try {
        val process = ProcessBuilder(listOf("git", *args))
            .directory(workdir)
            .redirectErrorStream(false)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        if (finished && process.exitValue() == 0) out.trim() else null
    } catch (_: Exception) {
        null
    }
}
