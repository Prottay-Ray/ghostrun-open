import { createServer } from "node:http";
import { existsSync, createReadStream, readFileSync } from "node:fs";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import { MongoClient } from "mongodb";

const __dirname = fileURLToPath(new URL(".", import.meta.url));
loadEnvFile(join(__dirname, ".env"));

const HOST = process.env.HOST || "127.0.0.1";
const PORT = Number(process.env.PORT || 4317);
const PUBLIC_DIR = join(__dirname, "public");

const config = {
  mongoUri: process.env.MONGO_URI || process.env.GHOSTRUN_MONGO_URI,
  mongoDb: process.env.MONGO_DB || process.env.GHOSTRUN_MONGO_DB || "ghostrun",
  traceCollection: process.env.MONGO_TRACE_COLLECTION || "traces",
  mappingCollection: process.env.MONGO_MAPPING_COLLECTION || "request_mappings",
  ollamaApiUrl: process.env.OLLAMA_API_URL || "https://ollama.com/api/chat",
  ollamaApiKey: process.env.OLLAMA_API_KEY,
  ollamaModel: process.env.OLLAMA_MODEL || "gpt-oss:120b",
};

let mongoClient;

function loadEnvFile(path) {
  if (!existsSync(path)) return;
  const text = readFileSync(path, "utf8");
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const idx = trimmed.indexOf("=");
    if (idx <= 0) continue;
    const key = trimmed.slice(0, idx).trim();
    const value = trimmed.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
    if (!process.env[key]) process.env[key] = value;
  }
}

async function db() {
  if (!config.mongoUri) {
    throw httpError(500, "MONGO_URI is not configured. Copy .env.example to .env and set it.");
  }
  if (!mongoClient) {
    mongoClient = new MongoClient(config.mongoUri, { appName: "ghostrun-demo-dashboard" });
    await mongoClient.connect();
  }
  return mongoClient.db(config.mongoDb);
}

function traces(db) {
  return db.collection(config.traceCollection);
}

function mappings(db) {
  return db.collection(config.mappingCollection);
}

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, `http://${req.headers.host}`);
    if (url.pathname === "/api/health") return json(res, await health());
    if (url.pathname === "/api/search" && req.method === "GET") return json(res, await search(url));
    if (url.pathname.startsWith("/api/traces/") && req.method === "GET") {
      return json(res, await getTrace(decodeURIComponent(url.pathname.slice("/api/traces/".length))));
    }
    if (url.pathname === "/api/ask" && req.method === "POST") {
      return json(res, await ask(await readJson(req)));
    }
    return serveStatic(url, res);
  } catch (err) {
    const status = err.statusCode || 500;
    json(res, { error: err.message || "Unexpected server error" }, status);
  }
});

async function health() {
  let mongo = "missing";
  if (config.mongoUri) {
    try {
      const database = await db();
      await database.command({ ping: 1 });
      mongo = "ok";
    } catch (err) {
      mongo = `error: ${err.message}`;
    }
  }
  return {
    mongo,
    db: config.mongoDb,
    traceCollection: config.traceCollection,
    mappingCollection: config.mappingCollection,
    ollama: config.ollamaApiKey ? "configured" : "missing",
    model: config.ollamaModel,
  };
}

async function search(url) {
  const q = (url.searchParams.get("q") || "").trim();
  const type = url.searchParams.get("type") || "auto";
  const limit = Math.min(Number(url.searchParams.get("limit") || 10), 25);
  if (!q) return { query: q, results: [] };

  const database = await db();
  const byRequestId = await traces(database).findOne({ _id: q }, { projection: traceSummaryProjection() });
  const filters = [];
  if (type === "auto") {
    filters.push(
      { "identifiers.bookingId": q },
      { "identifiers.bookingIds": q },
      { "identifiers.itineraryId": q },
      { "identifiers.paymentId": q },
      { "identifiers.paymentTransactionId": q },
      { "identifiers.transactionId": q },
      { requestId: q },
      { _id: q },
    );
  } else if (type === "requestId") {
    filters.push({ requestId: q }, { _id: q });
  } else {
    filters.push({ [`identifiers.${type}`]: q });
  }

  const mappingDocs = filters.length
    ? await mappings(database).find({ $or: filters }).sort({ updatedAt: -1 }).limit(limit).toArray()
    : [];

  const requestIds = new Set(mappingDocs.map((doc) => doc.requestId || doc._id));
  if (byRequestId) requestIds.add(byRequestId.requestId || byRequestId._id);

  const traceDocs = requestIds.size
    ? await traces(database)
        .find({ _id: { $in: [...requestIds] } }, { projection: traceSummaryProjection() })
        .limit(limit)
        .toArray()
    : [];
  const traceById = new Map(traceDocs.map((doc) => [doc.requestId || doc._id, doc]));
  if (byRequestId) traceById.set(byRequestId.requestId || byRequestId._id, byRequestId);

  const rows = [...requestIds].slice(0, limit).map((requestId) => {
    const mapping = mappingDocs.find((doc) => (doc.requestId || doc._id) === requestId);
    const trace = traceById.get(requestId);
    return summarizeSearchResult(requestId, mapping, trace);
  });

  return { query: q, results: rows };
}

async function getTrace(requestId) {
  if (!requestId) throw httpError(400, "requestId is required");
  const database = await db();
  const trace = await traces(database).findOne({ _id: requestId });
  if (!trace) throw httpError(404, `Trace not found: ${requestId}`);
  const mapping = await mappings(database).findOne({ _id: requestId });
  return { trace: normalizeMongoDoc(trace), mapping: normalizeMongoDoc(mapping) };
}

async function ask(body) {
  const requestId = String(body.requestId || "").trim();
  const question = String(body.question || "").trim();
  if (!requestId || !question) throw httpError(400, "requestId and question are required");
  if (!config.ollamaApiKey) throw httpError(500, "OLLAMA_API_KEY is not configured");

  const { trace, mapping } = await getTrace(requestId);
  const compact = compactTraceContext(trace, mapping);
  const response = await fetch(config.ollamaApiUrl, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      authorization: `Bearer ${config.ollamaApiKey}`,
    },
    body: JSON.stringify({
      model: body.model || config.ollamaModel,
      messages: [
        {
          role: "system",
          content:
            "You explain GhostRun payment traces for engineers. Be concise, cite frame ids when possible, and never invent facts outside the trace. Format the answer for a dashboard: short heading, bullets where helpful, light markdown, and one or two relevant emojis.",
        },
        {
          role: "user",
          content: `Question: ${question}\n\nTrace context:\n${compact}`,
        },
      ],
      stream: false,
      temperature: 0.2,
    }),
  });
  if (!response.ok) {
    const text = await response.text();
    throw httpError(response.status, `Ollama request failed: ${text.slice(0, 500)}`);
  }
  const payload = await response.json();
  const answer =
    payload?.choices?.[0]?.message?.content ||
    payload?.message?.content ||
    payload?.response ||
    JSON.stringify(payload, null, 2);
  return { answer, model: body.model || config.ollamaModel };
}

function compactTraceContext(trace, mapping) {
  const frames = trace.frames || [];
  const branches = trace.branches || [];
  const io = trace.io || [];
  const importantFrames = frames
    .filter((frame, idx) => idx === 0 || frame.branchRef != null || frame.ioRef != null || isOutcomeFrame(trace, frame))
    .slice(0, 80);
  const fallbackFrames = importantFrames.length ? importantFrames : frames.slice(0, 40);

  return [
    `Request: ${trace.requestId || trace._id}`,
    `Repo: ${trace.repo || "unknown"} @ ${trace.sourceCommitSha || "unknown"}`,
    `StartedAt: ${trace.startedAt || "unknown"}`,
    `Outcome: ${renderOutcome(trace.outcome)}`,
    `Identifiers: ${JSON.stringify(mapping?.identifiers || {})}`,
    "",
    "Frames:",
    ...fallbackFrames.map((frame) => {
      const method = shortMethod(frame.methodSig);
      const markers = [
        frame.branchRef != null ? `branch=${frame.branchRef}` : null,
        frame.ioRef != null ? `io=${frame.ioRef}` : null,
        isOutcomeFrame(trace, frame) ? "outcome" : null,
      ].filter(Boolean);
      return `#${frame.id} ${method} ${frame.sourceFile}:${frame.line}${markers.length ? ` [${markers.join(", ")}]` : ""} locals=${compactValue(frame.locals)}`;
    }),
    "",
    "Branches:",
    ...branches.slice(0, 60).map((b) => `#${b.id} ${b.sourceFile}:${b.line} ${b.conditionText} -> ${b.taken} drivenBy=${compactValue(b.drivenBy)}`),
    "",
    "IO:",
    ...io.slice(0, 40).map((event) => `#${event.id} ${event.kind} ${event.label} request=${compactValue(event.request)} response=${compactValue(event.response)}`),
  ].join("\n");
}

function traceSummaryProjection() {
  return {
    requestId: 1,
    repo: 1,
    sourceCommitSha: 1,
    startedAt: 1,
    outcome: 1,
    "frames.id": 1,
    "branches.id": 1,
    "io.id": 1,
  };
}

function summarizeSearchResult(requestId, mapping, trace) {
  return {
    requestId,
    repo: trace?.repo || mapping?.repo || "unknown",
    sourceCommitSha: trace?.sourceCommitSha || mapping?.sourceCommitSha || "unknown",
    startedAt: trace?.startedAt || mapping?.startedAt || null,
    updatedAt: mapping?.updatedAt || null,
    outcome: trace?.outcome || null,
    identifiers: mapping?.identifiers || {},
    counts: {
      frames: trace?.frames?.length || 0,
      branches: trace?.branches?.length || 0,
      io: trace?.io?.length || 0,
    },
  };
}

function isOutcomeFrame(trace, frame) {
  return trace?.outcome?.type === "ERROR" && trace.outcome.atFrameId === frame.id;
}

function renderOutcome(outcome) {
  if (!outcome) return "unknown";
  if (outcome.type === "SUCCESS") return "SUCCESS";
  if (outcome.type === "ERROR") return `ERROR at frame #${outcome.atFrameId}: ${outcome.message}`;
  return JSON.stringify(outcome);
}

function compactValue(value) {
  const text = JSON.stringify(value ?? {});
  return text.length > 500 ? `${text.slice(0, 500)}...` : text;
}

function shortMethod(sig = "") {
  const noArgs = sig.split("(")[0];
  const parts = noArgs.split(".");
  return parts.slice(-2).join(".");
}

async function readJson(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks).toString("utf8");
  return raw ? JSON.parse(raw) : {};
}

function normalizeMongoDoc(doc) {
  if (!doc) return null;
  return JSON.parse(JSON.stringify(doc));
}

function json(res, payload, status = 200) {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(payload));
}

function httpError(statusCode, message) {
  const err = new Error(message);
  err.statusCode = statusCode;
  return err;
}

function serveStatic(url, res) {
  const requested = url.pathname === "/" ? "/index.html" : url.pathname;
  const safePath = normalize(requested).replace(/^(\.\.[/\\])+/, "");
  const filePath = join(PUBLIC_DIR, safePath);
  if (!filePath.startsWith(PUBLIC_DIR) || !existsSync(filePath)) {
    res.writeHead(404, { "content-type": "text/plain" });
    res.end("Not found");
    return;
  }
  res.writeHead(200, { "content-type": mime(filePath) });
  createReadStream(filePath).pipe(res);
}

function mime(path) {
  return {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
  }[extname(path)] || "application/octet-stream";
}

server.listen(PORT, HOST, () => {
  console.log(`GhostRun demo dashboard: http://${HOST}:${PORT}`);
});

process.on("SIGINT", async () => {
  await mongoClient?.close();
  process.exit(0);
});
