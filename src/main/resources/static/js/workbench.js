const byId = (id) => document.getElementById(id);
const api = "/api/v1/research/runs";
const stages = {PLAN: "规划", COLLECT: "收集证据", SYNTHESIZE: "综合报告"};
const statuses = {QUEUED: "排队中", RUNNING: "执行中", SUCCEEDED: "已完成", FAILED: "失败", CANCELLED: "已取消"};
const events = {
  "run.queued": "任务入队",
  "stage.started": "开始",
  "stage.completed": "完成",
  "stage.recovered": "恢复",
  "stage.retry_scheduled": "等待重试",
  "run.succeeded": "报告已生成",
  "run.failed": "执行失败",
  "run.cancelled": "任务已取消"
};
const terminal = new Set(["SUCCEEDED", "FAILED", "CANCELLED"]);
let stream;
let activeId;
let request;

async function fetchRun(path, options) {
  const response = await fetch(api + path, options);
  const body = await response.json();
  if (!response.ok) {
    throw new Error(body.code || `HTTP ${response.status}`);
  }
  return body;
}

function error(message) {
  byId("error").textContent = message;
  byId("error").hidden = !message;
}

function item(parent, text) {
  const line = document.createElement("li");
  line.textContent = text;
  parent.append(line);
  return line;
}

function render(run) {
  if (activeId !== run.id) return;
  byId("status").textContent = statuses[run.status];
  byId("cancel").disabled = terminal.has(run.status);
  const report = run.checkpoint.report;
  byId("waiting").hidden = Boolean(report);
  byId("waiting").textContent = terminal.has(run.status)
    ? (run.errorCode || statuses[run.status])
    : `${stages[run.stage]} · 已完成 ${run.checkpoint.nextQuery} 项检索`;
  byId("report").hidden = !report;
  if (!report) return;

  const findings = byId("findings");
  const questions = byId("open-questions");
  const sources = byId("sources");
  findings.replaceChildren();
  questions.replaceChildren();
  sources.replaceChildren();
  for (const finding of report.findings) {
    const line = item(findings, finding.text);
    for (const id of finding.sourceIds) {
      const link = document.createElement("a");
      link.className = "citation";
      link.textContent = `[${id}]`;
      link.href = `#source-${id}`;
      line.append(link);
    }
  }
  byId("questions").hidden = report.openQuestions.length === 0;
  report.openQuestions.forEach((question) => item(questions, question));
  byId("evidence").hidden = run.checkpoint.sources.length === 0;
  for (const source of run.checkpoint.sources) {
    const line = item(sources, `${source.id} · `);
    line.id = `source-${source.id}`;
    const link = document.createElement("a");
    link.href = source.url;
    link.textContent = source.title;
    link.rel = "noreferrer";
    link.target = "_blank";
    const excerpt = document.createElement("p");
    excerpt.textContent = source.excerpt;
    line.append(link, excerpt);
  }
}

function watch(run) {
  stream?.close();
  activeId = run.id;
  byId("workspace").hidden = false;
  byId("run-id").textContent = run.id;
  byId("events").replaceChildren();
  render(run);
  const page = new URL(location.href);
  page.searchParams.set("run", run.id);
  history.replaceState({}, "", page);
  const subscription = new EventSource(`${api}/${run.id}/events`);
  stream = subscription;
  let lastEvent = 0;
  let refreshVersion = 0;
  for (const [eventType, label] of Object.entries(events)) {
    subscription.addEventListener(eventType, (message) => {
      if (activeId !== run.id || subscription !== stream) return;
      const event = JSON.parse(message.data);
      if (event.id <= lastEvent) return;
      lastEvent = event.id;
      const line = item(byId("events"), event.data.stage ? `${label} · ${stages[event.data.stage]}` : label);
      const time = document.createElement("time");
      time.dateTime = event.createdAt;
      time.textContent = new Date(event.createdAt).toLocaleTimeString("zh-CN");
      line.append(time);
      if (["run.succeeded", "run.failed", "run.cancelled"].includes(eventType)) subscription.close();
      const version = ++refreshVersion;
      fetchRun(`/${run.id}`).then((latest) => {
        if (version === refreshVersion) render(latest);
      }).catch((failure) => {
        if (activeId === run.id && version === refreshVersion) error(failure.message);
      });
    });
  }
}

byId("launch").addEventListener("submit", async (event) => {
  event.preventDefault();
  error("");
  const question = byId("question").value.trim();
  if (!request || request.question !== question) request = {question, key: crypto.randomUUID()};
  byId("submit").disabled = true;
  try {
    const run = await fetchRun("", {
      method: "POST",
      headers: {"Content-Type": "application/json", "Idempotency-Key": request.key},
      body: JSON.stringify({question})
    });
    request = undefined;
    watch(run);
  } catch (failure) {
    error(`提交失败 · ${failure.message}`);
  } finally {
    byId("submit").disabled = false;
  }
});

byId("cancel").addEventListener("click", async () => {
  error("");
  try {
    render(await fetchRun(`/${activeId}/cancel`, {method: "POST"}));
  } catch (failure) {
    error(`取消失败 · ${failure.message}`);
  }
});

const bookmarked = new URL(location.href).searchParams.get("run");
if (bookmarked && /^[0-9a-f-]{36}$/.test(bookmarked)) {
  fetchRun(`/${bookmarked}`).then((run) => {
    if (activeId) return;
    byId("question").value = run.question;
    watch(run);
  }).catch((failure) => error(`读取任务失败 · ${failure.message}`));
}
