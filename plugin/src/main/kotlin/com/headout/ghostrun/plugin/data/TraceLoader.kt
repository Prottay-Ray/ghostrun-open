package com.headout.ghostrun.plugin.data

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.cfg.CfgJsonFile
import com.headout.ghostrun.store.TraceStore
import com.headout.ghostrun.trace.Trace
import com.headout.ghostrun.trace.TraceJsonFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Where a loaded trace came from — shown in the UI so the demo can prove the offline fallback. */
enum class LoadSource { MONGO, LOCAL_JSON }

data class LoadResult(val trace: Trace, val cfg: CfgBundle?, val source: LoadSource)

/**
 * Loads a trace (+ its CFG) by requestId. Tries Mongo first when `GHOSTRUN_MONGO_URI` is configured,
 * then falls back to a local JSON cache so a network blip never breaks replay mid-demo. Pure logic —
 * no IntelliJ dependency — so it's callable off the EDT and unit-testable.
 */
class TraceLoader(
    private val mongoUri: String? = System.getenv(TraceStore.MONGO_URI_ENV),
    private val localDirs: List<Path> = defaultLocalDirs(),
) {
    fun load(requestId: String): LoadResult {
        if (!mongoUri.isNullOrBlank()) {
            runCatching { loadFromMongo(requestId) }.getOrNull()?.let { return it }
        }
        return loadFromLocal(requestId)
            ?: error("No trace for '$requestId' in Mongo or local cache ${localDirs.map { it.toString() }}")
    }

    private fun loadFromMongo(requestId: String): LoadResult? {
        val uri = mongoUri ?: return null
        val trace = TraceStore(uri = uri).use { it.load(requestId) } ?: return null
        return LoadResult(trace, trace.cfg, LoadSource.MONGO)
    }

    private fun loadFromLocal(requestId: String): LoadResult? {
        for (dir in localDirs) {
            val traceFile = dir.resolve("$requestId.json")
            if (Files.isRegularFile(traceFile)) {
                val trace = TraceJsonFile.import(traceFile)
                val cfgFile = dir.resolve("demo-cfgs.json")
                val cfg = trace.cfg
                    ?: if (Files.isRegularFile(cfgFile)) runCatching { CfgJsonFile.import(cfgFile) }.getOrNull() else null
                return LoadResult(trace, cfg, LoadSource.LOCAL_JSON)
            }
        }
        return null
    }

    companion object {
        /** Candidate offline-cache locations, in priority order. Override `GHOSTRUN_DATA_DIR` to add one. */
        fun defaultLocalDirs(): List<Path> = buildList {
            System.getenv("GHOSTRUN_DATA_DIR")?.let { add(Paths.get(it)) }
            add(Paths.get(System.getProperty("user.home"), ".ghostrun"))
            add(Paths.get("core", "build", "demo-export"))
            add(Paths.get("build", "demo-export"))
        }
    }
}
