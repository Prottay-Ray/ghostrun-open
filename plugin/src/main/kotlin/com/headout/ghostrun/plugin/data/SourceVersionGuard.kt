package com.headout.ghostrun.plugin.data

import java.io.File

/**
 * Source-version pinning guard. Compares the open project's git HEAD to the trace's captured
 * `sourceCommitSha` so highlighted line numbers can't silently point at the wrong code.
 */
object SourceVersionGuard {

    sealed interface Result {
        /** HEAD matches the captured commit — replay can proceed directly. */
        data class Match(val sha: String) : Result

        /** HEAD differs — the caller should warn and offer checkout / proceed-anyway / cancel. */
        data class Mismatch(val headSha: String, val expectedSha: String, val workingTreeDirty: Boolean) : Result

        /** No git repo found at the project root — proceed with a soft warning. */
        data object NoGit : Result
    }

    fun check(projectBasePath: String?, expectedSha: String): Result {
        val dir = projectBasePath?.let(::File) ?: return Result.NoGit
        val head = GitCli.head(dir) ?: return Result.NoGit
        return if (shaEquivalent(head, expectedSha)) {
            Result.Match(head)
        } else {
            Result.Mismatch(head, expectedSha, GitCli.isWorkingTreeDirty(dir))
        }
    }

    /** Tolerate short vs full SHAs by comparing on the shorter common prefix length (>= 7). */
    fun shaEquivalent(a: String, b: String): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        val n = minOf(a.length, b.length)
        if (n < 7) return false
        return a.regionMatches(0, b, 0, n, ignoreCase = true)
    }
}
