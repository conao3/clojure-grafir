"use strict";

const examples = {
  summit: `query SummitLeaderboard {
  players(league: "summit"
          limit: 4) {
    id
    name
    score
    privateNote
  }
}`,
  coast: `query CoastLeaderboard {
  players(league: "coast", limit: 2) {
    name
    score
    privateNote
  }
}`,
  variables: `query Leaderboard($league: String! = "summit", $limit: Int = 3) {
  standings: players(league: $league, limit: $limit) {
    player: name
    score
    privateNote
  }
}`
};

const defaultExample = "summit";
const defaultOptions = {
  batch: true,
  nonNull: false,
  staff: false
};

const byId = (id) => document.getElementById(id);
const query = byId("query");
const lines = byId("lines");
const example = byId("example");
const options = ["batch", "nonNull", "staff"].map(byId);
const runButton = byId("run");
const status = byId("status");
let activeRequest;

function element(tag, content, className) {
  const node = document.createElement(tag);
  if (content !== undefined) node.textContent = content;
  if (className) node.className = className;
  return node;
}

function pill(id, content, warning = false) {
  const node = byId(id);
  node.hidden = !content;
  node.textContent = content;
  node.classList.toggle("warning", warning);
}

function setStatus(text, warning = false) {
  status.textContent = text;
  status.classList.toggle("warning", warning);
}

function updateLines() {
  const count = query.value.split("\n").length;
  lines.textContent = Array.from({ length: count }, (_, index) => index + 1).join("\n");
  lines.scrollTop = query.scrollTop;
}

function readStateFromUrl() {
  const params = new URLSearchParams(window.location.search);
  const rawExample = params.get("example");
  example.value = rawExample && Object.hasOwn(examples, rawExample) ? rawExample : defaultExample;
  for (const input of options) {
    const raw = params.get(input.id);
    input.checked = raw === "1" ? true : raw === "0" ? false : defaultOptions[input.id];
  }
  query.value = examples[example.value];
  query.scrollTop = 0;
  query.scrollLeft = 0;
  updateLines();
}

function syncStateToUrl() {
  const params = new URLSearchParams();
  if (example.value !== defaultExample) {
    params.set("example", example.value);
  }
  for (const input of options) {
    if (input.checked !== defaultOptions[input.id]) {
      params.set(input.id, input.checked ? "1" : "0");
    }
  }
  const qs = params.toString();
  const nextUrl = window.location.pathname + (qs ? "?" + qs : "") + window.location.hash;
  if (nextUrl !== window.location.pathname + window.location.search + window.location.hash) {
    window.history.replaceState(null, "", nextUrl);
  }
}

function pathText(path) {
  return path.reduce((text, part) => part === "*" ? text + "[*]" : text + "." + part, "").slice(1);
}

function duration(ns) {
  if (ns < 1000) return ns + " ns";
  if (ns < 1000000) return (ns / 1000).toFixed(1) + " µs";
  return (ns / 1000000).toFixed(2) + " ms";
}

function renderPlan(report, steps, elapsed) {
  const panel = byId("plan");
  panel.replaceChildren();
  byId("cost").textContent = report?.["cost-bound"] ?? "-";
  byId("time").textContent = elapsed === undefined ? "-" : duration(elapsed);
  const measured = new Map(steps.map((row) => [row["step-id"], row]));
  const scoreFields = report?.fields.filter((row) => row.field.join(".") === "Player.score") ?? [];
  const scoreSteps = new Set(scoreFields.map((row) => row["step/id"]));
  byId("calls").textContent = scoreFields.length
    ? Array.from(scoreSteps).reduce((total, id) => total + (measured.get(id)?.calls ?? 0), 0)
    : "-";
  const auth = report?.checks.some((check) => check.static === "dynamic") ? "per record" : report?.authorization;
  pill("auth", auth ? "Auth: " + auth : "", auth === "denied");
  if (!report?.fields.length) {
    panel.append(element("p", "No fields were planned.", "placeholder"));
    return;
  }

  const table = element("table", undefined, "plan-table");
  const headings = table.createTHead().insertRow();
  for (const text of ["Response path", "Step", "Measured work"]) {
    const header = element("th", text);
    header.scope = "col";
    headings.append(header);
  }
  const body = table.createTBody();
  for (const field of report.fields) {
    const row = body.insertRow();
    const path = row.insertCell();
    path.append(element("code", pathText(field.path)));
    const nullTarget = pathText(field["null-at"]) || "data";
    if (nullTarget !== pathText(field.path)) {
      path.append(element("span", "Nulls " + nullTarget, "plan-detail"));
    }
    const kind = { "batch-resolve": "Batch resolve", resolve: "Resolve" }[field.step] ?? field.step ?? "Read / shape";
    row.insertCell().append(element("span", kind, field["batch?"] ? "batched" : ""));
    const metric = measured.get(field["step/id"]);
    const work = row.insertCell();
    if (!metric) {
      work.textContent = "-";
      continue;
    }
    work.textContent = metric.calls + (metric.calls === 1 ? " call" : " calls");
    if (metric.calls) {
      const details = [];
      if (metric["batch-sizes"].length && field["batch?"]) {
        details.push("Batch " + metric["batch-sizes"].join(", "));
      }
      details.push(duration(metric["duration-ns"]));
      if (metric.errors) details.push(metric.errors + (metric.errors === 1 ? " step error" : " step errors"));
      work.append(element("span", details.join(" / "), "plan-detail"));
    }
  }
  panel.append(table);
  if (report.checks.length) {
    const checks = element("details", undefined, "checks");
    checks.append(element("summary", "Authorization checks (" + report.checks.length + ")"));
    const items = element("ul");
    for (const check of report.checks) {
      items.append(element("li", pathText(check.path) + " / " + check.static + " / on deny: " + check["on-deny"]));
    }
    checks.append(items);
    panel.append(checks);
  }
}

function highlight(node, text, pattern, tokenClass) {
  const content = document.createDocumentFragment();
  let cursor = 0;
  for (const match of text.matchAll(pattern)) {
    content.append(text.slice(cursor, match.index), element("span", match[0], tokenClass(match[0])));
    cursor = match.index + match[0].length;
  }
  content.append(text.slice(cursor));
  node.replaceChildren(content);
}

function renderResponse(response) {
  const errors = response.errors?.length ?? 0;
  pill("response-state", errors ? errors + (errors === 1 ? " error" : " errors") : "JSON", errors > 0);
  const json = JSON.stringify(response, null, 2);
  highlight(byId("response"), json,
    /"(?:[^"\\]|\\.)*":?|\b(?:true|false|null)\b|-?\d+(?:\.\d+)?(?:e[+-]?\d+)?/gi,
    (token) => token.endsWith(":") ? "key" : token.startsWith('"') ? "string" :
      /^[-\d]/.test(token) ? "number" : "literal");
}

function renderSql(preview) {
  const panel = byId("sql");
  panel.replaceChildren();
  if (!preview?.statements?.length) {
    const message = preview?.error ?? (preview ? "This operation generates no SQL." : "A valid plan is needed for the SQL preview.");
    panel.append(element("p", message, "placeholder"));
    return;
  }

  for (const statement of preview.statements) {
    const article = element("article", undefined, "sql-statement");
    article.append(element("h3", pathText(statement.path) || "Root query"));
    const sql = element("pre");
    const formatted = statement.sql.replace(/"[^"]*"| (FROM|WHERE|ORDER BY|LIMIT|OFFSET) /g,
      (match, clause) => clause ? "\n" + clause + " " : match);
    highlight(sql, formatted, /"[^"]*"|\b(?:SELECT|AS|FROM|CASE|WHEN|THEN|ELSE|END|NULL|WHERE|ORDER BY|ASC|DESC|LIMIT|OFFSET)\b|\?/g,
      (token) => token === "?" ? "literal" : token.startsWith('"') ? "string" : "sql-keyword");
    const parameters = element("dl");
    parameters.append(element("dt", "Bound parameters"));
    const values = element("dd");
    values.append(element("code", JSON.stringify(statement.parameters)));
    parameters.append(values);
    article.append(sql, parameters);
    panel.append(article);
  }
}

async function run() {
  activeRequest?.abort();
  const request = new AbortController();
  activeRequest = request;
  runButton.setAttribute("aria-busy", "true");
  setStatus("Running…");
  const settings = new URLSearchParams(options.map((input) => [input.id, input.checked ? "1" : "0"]));

  try {
    const response = await fetch("/api/run?" + settings, {
      method: "POST",
      headers: { "Content-Type": "application/graphql" },
      body: query.value,
      signal: request.signal
    });
    const result = await response.json();
    if (activeRequest !== request) return;
    if (!response.ok) throw new Error(result.error);
    renderPlan(result.report, result.steps, result["duration-ns"]);
    renderResponse(result.response);
    renderSql(result.postgres);
    setStatus(result.response.errors?.length ? "Completed with errors" : "Query complete",
      Boolean(result.response.errors?.length));
  } catch (error) {
    if (activeRequest !== request) return;
    renderPlan(null, []);
    pill("response-state", "");
    byId("response").textContent = error.message || "The request failed.";
    renderSql(null);
    setStatus("Request failed", true);
  } finally {
    if (activeRequest === request) {
      activeRequest = undefined;
      runButton.removeAttribute("aria-busy");
    }
  }
}

function loadExample() {
  query.value = examples[example.value];
  query.scrollTop = 0;
  query.scrollLeft = 0;
  updateLines();
  syncStateToUrl();
  run();
}

query.addEventListener("input", () => {
  updateLines();
  activeRequest?.abort();
  activeRequest = undefined;
  runButton.removeAttribute("aria-busy");
  setStatus("Query edited", false);
});
query.addEventListener("scroll", () => { lines.scrollTop = query.scrollTop; });
example.addEventListener("change", loadExample);
for (const input of options) {
  input.addEventListener("change", () => {
    syncStateToUrl();
    run();
  });
}
runButton.addEventListener("click", run);
window.addEventListener("popstate", () => {
  readStateFromUrl();
  run();
});
document.addEventListener("keydown", (event) => {
  if ((event.ctrlKey || event.metaKey) && event.key === "Enter") {
    event.preventDefault();
    run();
  }
});
readStateFromUrl();
syncStateToUrl();
run();
