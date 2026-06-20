package com.headout.ghostrun.sample

/**
 * Fixture with an `if`, an `if/else`, and a loop — used by both [MethodAnalyzer] unit tests (static CFG)
 * and the runtime capture test (branch coverage). Kept dependency-free so the agent can capture it in-process.
 */
class BranchSample {

    /** A plain `if` guard (no else body). */
    fun guard(amount: Int): Int {
        var result = amount
        if (amount > 100) {
            result = amount * 2
        }
        return result
    }

    /** An `if/else`. */
    fun classify(country: String): String {
        return if (country == "FR") {
            "eu"
        } else {
            "intl"
        }
    }

    /** A counted loop (backward branch). */
    fun sum(n: Int): Int {
        var total = 0
        var i = 0
        while (i < n) {
            total += i
            i++
        }
        return total
    }
}
