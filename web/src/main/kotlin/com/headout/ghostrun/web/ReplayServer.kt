package com.headout.ghostrun.web

import com.headout.ghostrun.store.TraceStore
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

/**
 * GhostRun sharing service. A teammate opens `http://<host>/replay/<requestId>`; the page deep-links
 * into IntelliJ (`jetbrains://idea/ghostrun-replay?requestId=...`) and, if the IDE/plugin isn't there,
 * falls back to a server-rendered summary of the trace (loaded from Mongo) + an install prompt.
 *
 * Runs on localhost for the demo. `./gradlew :web:run` (port via GHOSTRUN_WEB_PORT, default 8765).
 */
fun main() {
    val port = System.getenv("GHOSTRUN_WEB_PORT")?.toIntOrNull() ?: 8765
    println("GhostRun sharing service on http://localhost:$port  (try /replay/<requestId>)")
    embeddedServer(CIO, port = port, module = Application::ghostrunModule).start(wait = true)
}

fun Application.ghostrunModule() {
    routing {
        get("/") {
            call.respondText(indexHtml(), ContentType.Text.Html)
        }
        get("/replay/{requestId}") {
            val requestId = call.parameters["requestId"].orEmpty()
            call.respondText(replayHtml(requestId), ContentType.Text.Html)
        }
    }
}

/**
 * Deep link into the IDE. Defaults to the product scheme `idea://ghostrun-replay?...` (registered by a
 * standalone IntelliJ install, like the well-known `idea://open?file=...`). Set `GHOSTRUN_IDE_SCHEME`
 * to another product code (e.g. `pycharm`), or to `jetbrains` to use the Toolbox form
 * `jetbrains://idea/ghostrun-replay?...` (only registered when JetBrains Toolbox is installed).
 */
internal fun deepLink(requestId: String): String {
    val scheme = System.getenv("GHOSTRUN_IDE_SCHEME")?.trim()?.ifBlank { null } ?: "idea"
    val query = "requestId=${requestId.urlEncode()}"
    return if (scheme == "jetbrains") "jetbrains://idea/ghostrun-replay?$query" else "$scheme://ghostrun-replay?$query"
}

/** The Toolbox-form link, offered as an alternative on the page. */
internal fun toolboxLink(requestId: String): String =
    "jetbrains://idea/ghostrun-replay?requestId=${requestId.urlEncode()}"

private fun indexHtml(): String = page(
    title = "GhostRun",
    body = """
        <h1>GhostRun</h1>
        <p>Time-travel replay for a production <code>requestId</code>.</p>
        <p>Open <code>/replay/&lt;requestId&gt;</code> to replay a captured request in IntelliJ.</p>
    """.trimIndent(),
)

internal fun replayHtml(requestId: String): String {
    if (requestId.isBlank()) return page("GhostRun", "<p>Missing requestId.</p>")
    val safeId = requestId.escapeHtml()
    val link = deepLink(requestId)
    val toolbox = toolboxLink(requestId)
    val fallback = traceSummaryHtml(requestId)

    return page(
        title = "GhostRun · $safeId",
        body = """
            <h1>GhostRun replay</h1>
            <p>requestId: <code>$safeId</code></p>
            <p id="status">Opening in IntelliJ…</p>
            <p><a id="open" href="$link">▶ Open in IntelliJ</a></p>
            <div id="fallback" style="display:none">
              <hr/>
              <p><b>IntelliJ didn't open?</b> Make sure the GhostRun plugin is installed, then click
                 “Open in IntelliJ” again. Using <b>JetBrains Toolbox</b>?
                 <a href="$toolbox">try the Toolbox link</a>.</p>
              $fallback
            </div>
            <script>
              setTimeout(function () {
                document.getElementById('status').textContent =
                  'If IntelliJ did not focus, use the link below or see the summary.';
                document.getElementById('fallback').style.display = 'block';
              }, 1500);
              window.location = document.getElementById('open').getAttribute('href');
            </script>
        """.trimIndent(),
    )
}

/** Server-side fallback: render a compact summary of the trace if it can be loaded from Mongo. */
private fun traceSummaryHtml(requestId: String): String {
    if (System.getenv(TraceStore.MONGO_URI_ENV).isNullOrBlank()) {
        return "<p><i>Web preview unavailable (no Mongo configured on the server).</i></p>"
    }
    val trace = runCatching { TraceStore().use { it.load(requestId) } }.getOrNull()
        ?: return "<p><i>No trace found for this requestId.</i></p>"
    return renderSummary(trace)
}

private fun renderSummary(trace: Trace): String {
    val outcome = when (val o = trace.outcome) {
        is Outcome.Success -> "SUCCESS"
        is Outcome.Error -> "ERROR — ${o.message.escapeHtml()}"
    }
    val frames = trace.frames.take(25).joinToString("") { f ->
        "<li><code>${f.sourceFile.escapeHtml()}:${f.line}</code> ${f.methodSig.escapeHtml()}</li>"
    }
    val branches = trace.branches.take(20).joinToString("") { b ->
        "<li><code>${b.sourceFile.escapeHtml()}:${b.line}</code> ${b.conditionText.escapeHtml()} → <b>${b.taken.escapeHtml()}</b></li>"
    }
    return """
        <h3>Web preview</h3>
        <p>repo <code>${trace.repo.escapeHtml()}@${trace.sourceCommitSha.take(8)}</code> · $outcome ·
           ${trace.frames.size} frames · ${trace.branches.size} branches · ${trace.io.size} I/O</p>
        <h4>Frames</h4><ol>$frames</ol>
        ${if (branches.isNotEmpty()) "<h4>Branch decisions</h4><ul>$branches</ul>" else ""}
    """.trimIndent()
}

private fun page(title: String, body: String): String = """
    <!doctype html><html lang="en"><head><meta charset="utf-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1"/>
    <title>${title.escapeHtml()}</title>
    <style>
      body{font-family:-apple-system,Segoe UI,Roboto,sans-serif;max-width:760px;margin:40px auto;padding:0 16px;color:#222}
      code{background:#f4f4f4;padding:1px 5px;border-radius:4px}
      a#open{display:inline-block;padding:8px 14px;background:#2E7D32;color:#fff;border-radius:6px;text-decoration:none}
      li{margin:2px 0}
    </style></head><body>$body</body></html>
""".trimIndent()

private fun String.escapeHtml(): String = buildString {
    for (c in this@escapeHtml) when (c) {
        '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
        '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c)
    }
}

private fun String.urlEncode(): String =
    java.net.URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")
