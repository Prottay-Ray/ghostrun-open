# GhostRun — Time-Travel Debugger for a Production `requestId`

> Hackathon build (Hackin '26). GhostRun is a **standalone** product. wall-street is only the
> instrumentation target and is **never modified**.

GhostRun replays a single production request — identified by its MDC `requestId` — inside IntelliJ.
Given a `requestId`, it loads a captured trace of the checkout/payment flow and lets you step
**forward and backward** through the actual source, inspect the **real captured values** (method
args/returns, DB rows, Redis values, fraud-API responses), see **which branch each conditional
took**, and **fork the timeline** to explore the path the code *didn't* take — without re-running
anything. An LLM narrates the "why", strictly grounded in the trace.

## Modules

| Module    | Purpose                                                      | Phase |
|-----------|--------------------------------------------------------------|-------|
| `:core`   | Trace model, Mongo access, CFG model, counterfactual, LLM    | 0–4   |
| `:plugin` | IntelliJ replay plugin (Community Edition target)            | 2     |
| `:agent`  | ByteBuddy capture agent (`-javaagent`, config-driven)        | 5 ⟂   |
| `:web`    | Shareable-link service (Ktor, localhost)                     | 6 ⟂   |

⟂ = stretch.

## Build & test

```bash
./gradlew build          # all modules
./gradlew :core:test     # core unit tests (live Mongo test auto-skips if unconfigured)
```

JDK 17 required. The Gradle wrapper is self-contained — no global Gradle install needed.

## Configuration (env vars — never commit secrets)

| Variable                  | Used by | Meaning                                              |
|---------------------------|---------|------------------------------------------------------|
| `GHOSTRUN_MONGO_URI`      | `:core` | Cloud Mongo / Atlas connection string                |
| `GHOSTRUN_MONGO_DB`       | `:core` | Database name (default `ghostrun`)                   |
| `GHOSTRUN_LLM`            | `:core` | `ollama` \| `gemini` (Phase 4)                       |
| `GHOSTRUN_OLLAMA_API_KEY` | `:core` | Ollama Cloud API key (Phase 4)                       |
| `GHOSTRUN_OLLAMA_URL`     | `:core` | Ollama Cloud endpoint (Phase 4)                      |

## Trace contract (the spine)

One Mongo document per request, `_id == requestId`. Two invariants every phase relies on:

- **Source-version pinning** — `repo` + `sourceCommitSha` let the plugin confirm the open project
  matches the captured source before highlighting line numbers.
- **Branch identity** — `BranchHit.branchId` joins 1:1 to a CFG node via the stable scheme
  `"{sourceFile}:{line}:{branchKind}:{ordinal}"` (`BranchId.of(...)`). The counterfactual forker
  re-walks exactly this join.

See `core/src/main/kotlin/com/headout/ghostrun/trace/TraceModel.kt`.
