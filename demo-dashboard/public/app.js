const state = {
  trace: null,
  mapping: null,
  selectedFrameId: null,
};

const $ = (id) => document.getElementById(id);

window.addEventListener("DOMContentLoaded", () => {
  $("search").addEventListener("click", search);
  $("query").addEventListener("keydown", (event) => {
    if (event.key === "Enter") search();
  });
  $("ask").addEventListener("click", ask);
  document.querySelectorAll(".tab").forEach((tab) => tab.addEventListener("click", switchTab));
  document.querySelectorAll("[data-question]").forEach((btn) => {
    btn.addEventListener("click", () => {
      $("question").value = btn.dataset.question;
      switchTab({ currentTarget: document.querySelector('[data-tab="ask"]') });
    });
  });
  refreshHealth();
});

async function refreshHealth() {
  try {
    const health = await getJson("/api/health");
    $("health").textContent = `Mongo ${health.mongo} · ${health.db}.${health.traceCollection} · Ollama ${health.ollama} · ${health.model}`;
  } catch (err) {
    $("health").textContent = err.message;
  }
}

async function search() {
  const q = $("query").value.trim();
  const type = $("type").value;
  if (!q) return;
  $("results").className = "result-list empty";
  $("results").textContent = "Searching...";
  try {
    const data = await getJson(`/api/search?q=${encodeURIComponent(q)}&type=${encodeURIComponent(type)}`);
    renderResults(data.results || []);
  } catch (err) {
    $("results").textContent = err.message;
  }
}

function renderResults(results) {
  const el = $("results");
  el.className = "result-list";
  if (!results.length) {
    el.className = "result-list empty";
    el.textContent = "No matching traces.";
    return;
  }
  el.innerHTML = results
    .map((row) => {
      const status = outcomeType(row.outcome);
      return `
        <div class="result" data-request-id="${escapeAttr(row.requestId)}">
          <div class="result-title">
            <span>${escapeHtml(shortId(row.requestId))}</span>
            <button class="mini-copy" data-copy="${escapeAttr(row.requestId)}" title="Copy request ID" aria-label="Copy request ID">
              <span class="copy-indicator">Copy</span>
            </button>
            <span class="${status === "ERROR" ? "status-error" : "status-success"}">${status || "UNKNOWN"}</span>
          </div>
          <div class="muted">${escapeHtml(row.repo)} · ${formatTime(row.startedAt)}</div>
          <div class="badges">
            <span class="badge">${row.counts.frames} frames</span>
            <span class="badge branch">${row.counts.branches} branches</span>
            <span class="badge io">${row.counts.io} io</span>
          </div>
        </div>`;
    })
    .join("");
  el.querySelectorAll(".result").forEach((node) => {
    node.addEventListener("click", () => loadTrace(node.dataset.requestId));
  });
  bindCopyButtons(el);
}

async function loadTrace(requestId) {
  markActive(".result", requestId, "requestId");
  $("summary").className = "summary empty";
  $("summary").textContent = "Loading trace...";
  try {
    const data = await getJson(`/api/traces/${encodeURIComponent(requestId)}`);
    state.trace = data.trace;
    state.mapping = data.mapping;
    state.selectedFrameId = state.trace?.frames?.[0]?.id ?? null;
    renderTrace();
  } catch (err) {
    $("summary").textContent = err.message;
  }
}

function renderTrace() {
  renderSummary();
  renderTimeline();
  renderFrameDetails();
}

function renderSummary() {
  const trace = state.trace;
  const ids = state.mapping?.identifiers || {};
  const status = outcomeType(trace.outcome);
  const requestId = trace.requestId || trace._id;
  const identifierChips = Object.entries(ids)
    .flatMap(([key, values]) => asArray(values).map((value) => ({ key, value })))
    .map(({ key, value }) => `
      <button class="copy-chip" data-copy="${escapeAttr(value)}" title="Copy ${escapeAttr(key)}">
        <span>${escapeHtml(key)}</span>
        <strong>${escapeHtml(String(value))}</strong>
        <span class="copy-indicator">Copy</span>
      </button>
    `)
    .join("");
  $("summary").className = "summary";
  $("summary").innerHTML = `
    <div class="summary-grid">
      <div class="metric outcome"><span>Outcome</span><strong class="${status === "ERROR" ? "status-error" : "status-success"}">${status}</strong></div>
      <div class="metric request-metric">
        <span>Request</span>
        <button class="copy-value" data-copy="${escapeAttr(requestId)}" title="Copy request ID">
          <span class="copy-text">${escapeHtml(requestId)}</span>
          <span class="copy-indicator">Copy</span>
        </button>
      </div>
      <div class="metric"><span>Started</span><strong>${formatTime(trace.startedAt)}</strong></div>
      <div class="metric"><span>Repo</span><strong>${escapeHtml(trace.repo || "unknown")}</strong></div>
      <div class="metric"><span>Counts</span><strong>${trace.frames?.length || 0} frames · ${trace.branches?.length || 0} branches · ${trace.io?.length || 0} io</strong></div>
    </div>
    <div class="identifier-row">${identifierChips || '<span class="empty">No mapped identifiers captured.</span>'}</div>`;
  bindCopyButtons($("summary"));
}

function renderTimeline() {
  const trace = state.trace;
  const outcomeFrame = trace.outcome?.type === "ERROR" ? trace.outcome.atFrameId : null;
  $("timeline").className = "timeline-list";
  $("timeline").innerHTML = (trace.frames || [])
    .map((frame) => {
      const badges = [
        frame.branchRef != null ? '<span class="badge branch">branch</span>' : "",
        frame.ioRef != null ? '<span class="badge io">io</span>' : "",
        outcomeFrame === frame.id ? '<span class="badge error">error</span>' : "",
        frame.locals?.return !== undefined ? '<span class="badge">return</span>' : "",
      ].join("");
      return `
        <div class="frame ${frame.id === state.selectedFrameId ? "active" : ""}" data-frame-id="${frame.id}">
          <div class="frame-id">#${frame.id}</div>
          <div class="frame-body">
            <div class="frame-title"><span>${escapeHtml(shortMethod(frame.methodSig))}</span><span class="frame-location">${escapeHtml(frame.sourceFile)}:${frame.line}</span></div>
            <div class="method-sig">${escapeHtml(frame.methodSig)}</div>
            <div class="badges">${badges}</div>
          </div>
        </div>`;
    })
    .join("");
  $("timeline").querySelectorAll(".frame").forEach((node) => {
    node.addEventListener("click", () => {
      state.selectedFrameId = Number(node.dataset.frameId);
      renderTimeline();
      renderFrameDetails();
    });
  });
}

function renderFrameDetails() {
  const frame = state.trace?.frames?.find((item) => item.id === state.selectedFrameId);
  if (!frame) {
    $("frameDetails").className = "empty";
    $("frameDetails").textContent = "Pick a frame.";
    return;
  }
  const branch = state.trace.branches?.find((item) => item.id === frame.branchRef);
  const io = state.trace.io?.find((item) => item.id === frame.ioRef);
  $("frameDetails").className = "";
  $("frameDetails").innerHTML = `
    <div class="frame-detail-title">${escapeHtml(shortMethod(frame.methodSig))}</div>
    <pre>${escapeHtml(JSON.stringify({ frame, branch, io }, null, 2))}</pre>
  `;
}

async function ask() {
  const question = $("question").value.trim();
  if (!state.trace?.requestId && !state.trace?._id) {
    $("answer").textContent = "Load a trace first.";
    return;
  }
  if (!question) return;
  setAskLoading(true);
  try {
    const data = await postJson("/api/ask", {
      requestId: state.trace.requestId || state.trace._id,
      question,
    });
    $("answer").className = "answer";
    $("answer").innerHTML = renderAnswer(data.answer);
  } catch (err) {
    $("answer").className = "answer status-error";
    $("answer").textContent = err.message;
  } finally {
    setAskLoading(false);
  }
}

function setAskLoading(isLoading) {
  $("ask").disabled = isLoading;
  $("ask").classList.toggle("loading", isLoading);
  $("ask").querySelector(".btn-label").textContent = isLoading ? "Thinking..." : "Ask Ollama";
  $("ask").querySelector(".btn-spinner").classList.toggle("hidden", !isLoading);
  if (isLoading) {
    $("answer").className = "answer loading-answer";
    $("answer").innerHTML = `
      <div class="thinking">
        <span></span><span></span><span></span>
      </div>
      <p>Reading the trace and preparing a grounded answer...</p>
    `;
  }
}

function switchTab(event) {
  const tab = event.currentTarget.dataset.tab;
  document.querySelectorAll(".tab").forEach((node) => node.classList.toggle("active", node.dataset.tab === tab));
  $("frame-tab").classList.toggle("hidden", tab !== "frame");
  $("ask-tab").classList.toggle("hidden", tab !== "ask");
}

async function getJson(url) {
  const res = await fetch(url);
  const data = await res.json();
  if (!res.ok) throw new Error(data.error || res.statusText);
  return data;
}

async function postJson(url, body) {
  const res = await fetch(url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  const data = await res.json();
  if (!res.ok) throw new Error(data.error || res.statusText);
  return data;
}

function markActive(selector, id, datasetKey) {
  document.querySelectorAll(selector).forEach((node) => {
    node.classList.toggle("active", node.dataset[datasetKey] === id);
  });
}

function bindCopyButtons(root) {
  root.querySelectorAll("[data-copy]").forEach((node) => {
    node.addEventListener("click", async (event) => {
      event.stopPropagation();
      const value = node.dataset.copy || "";
      await copyText(value);
      node.classList.add("copied");
      node.setAttribute("aria-label", "Copied");
      const indicator = node.querySelector(".copy-indicator");
      if (indicator) indicator.textContent = "Copied";
      setTimeout(() => {
        node.classList.remove("copied");
        if (indicator) indicator.textContent = "Copy";
      }, 900);
    });
  });
}

async function copyText(value) {
  if (navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(value);
    return;
  }
  const input = document.createElement("textarea");
  input.value = value;
  input.style.position = "fixed";
  input.style.opacity = "0";
  document.body.appendChild(input);
  input.select();
  document.execCommand("copy");
  input.remove();
}

function renderAnswer(text = "") {
  const normalized = text.replace(/\r\n/g, "\n").trim();
  if (!normalized) return '<div class="empty">No answer returned.</div>';

  const sections = [];
  let paragraph = [];
  let list = [];
  let code = null;

  const flushParagraph = () => {
    if (!paragraph.length) return;
    const text = paragraph.join(" ").trim();
    const clean = text.replace(/^#{1,4}\s*/, "");
    if (!sections.length && clean.length < 90) {
      sections.push(`<h3>✨ ${inlineFormat(clean)}</h3>`);
    } else {
      sections.push(`<p>${inlineFormat(text)}</p>`);
    }
    paragraph = [];
  };

  const flushList = () => {
    if (!list.length) return;
    sections.push(`<ul>${list.map((item) => `<li>${inlineFormat(item)}</li>`).join("")}</ul>`);
    list = [];
  };

  normalized.split("\n").forEach((line) => {
    const fence = line.match(/^\s*```([a-zA-Z0-9_-]*)\s*$/);
    if (fence) {
      if (code) {
        sections.push(`<pre class="answer-code"><code>${escapeHtml(code.lines.join("\n"))}</code></pre>`);
        code = null;
      } else {
        flushParagraph();
        flushList();
        code = { language: fence[1], lines: [] };
      }
      return;
    }

    if (code) {
      code.lines.push(line);
      return;
    }

    if (!line.trim()) {
      flushParagraph();
      flushList();
      return;
    }

    const bullet = line.match(/^\s*[-*]\s+(.+)$/);
    if (bullet) {
      flushParagraph();
      list.push(bullet[1]);
      return;
    }

    flushList();
    paragraph.push(line.trim());
  });

  flushParagraph();
  flushList();
  if (code) {
    sections.push(`<pre class="answer-code"><code>${escapeHtml(code.lines.join("\n"))}</code></pre>`);
  }
  return sections.join("");
}

function inlineFormat(value) {
  return escapeHtml(value)
    .replace(/`([^`]+)`/g, "<code>$1</code>")
    .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
    .replace(/\*([^*]+)\*/g, "<strong>$1</strong>")
    .replace(/(#[0-9]+)/g, '<span class="frame-ref">$1</span>');
}

function outcomeType(outcome) {
  return outcome?.type || (outcome === "SUCCESS" ? "SUCCESS" : null);
}

function shortMethod(sig = "") {
  const noArgs = sig.split("(")[0];
  return noArgs.split(".").slice(-2).join(".");
}

function shortId(id = "") {
  return id.length > 14 ? `${id.slice(0, 8)}...${id.slice(-4)}` : id;
}

function asArray(value) {
  if (Array.isArray(value)) return value;
  if (value == null) return [];
  return [value];
}

function formatTime(value) {
  if (!value) return "unknown";
  const n = typeof value === "object" && value.$numberLong ? Number(value.$numberLong) : Number(value);
  return Number.isFinite(n) ? new Date(n).toLocaleString() : String(value);
}

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (ch) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    '"': "&quot;",
    "'": "&#039;",
  })[ch]);
}

function escapeAttr(value) {
  return escapeHtml(value).replace(/`/g, "&#096;");
}
