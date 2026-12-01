const byId = (id) => document.getElementById(id);
const base = "/api/v1";
const modeLabels = {
  RESEARCH: "规划多条公开检索，再输出带引文的研究报告。",
  WEB_QA: "针对问题检索一次公开资料，汇总可核实的回答。",
  FILE_QA: "在所选文档中检索片段，回答附带出处定位。",
  PRESENTATION: "用选中文档或公开资料制作可编辑的 PowerPoint。",
  BRIEFING: "结合内部文档和公开来源，生成报告及 PowerPoint。"
};
const stages = {PLAN: "规划", DOCUMENT_SEARCH: "文档检索", COLLECT: "公开检索", SYNTHESIZE: "综合报告", RENDER: "生成 PPTX"};
const labels = {QUEUED: "排队中", RUNNING: "执行中", SUCCEEDED: "已完成", FAILED: "失败", CANCELLED: "已取消"};
const eventLabels = {
  "run.queued": "任务入队", "stage.started": "开始", "stage.completed": "完成",
  "stage.recovered": "恢复", "stage.retry_scheduled": "等待重试", "artifact.ready": "PPTX 已保存",
  "run.succeeded": "任务完成", "run.failed": "执行失败", "run.cancelled": "任务已取消", "run.archived": "已归档"
};
const messages = {
  UNAUTHORIZED: "请使用工作区访问令牌连接。",
  DOCUMENT_REQUIRED: "请选择参考文档，或载入内置示例。",
  DOCUMENT_PARSE_FAILED: "无法解析这个文件，请检查格式或是否加密。",
  DOCUMENT_HAS_NO_TEXT: "文件中没有可检索文本。",
  DOCUMENT_TOO_LARGE: "文件超出 5 MB。",
  INVALID_QUESTION: "问题不能为空，且长度须在 2000 字符以内。",
  IDEMPOTENCY_CONFLICT: "提交内容发生变化，请重新发起任务。"
};
const terminal = new Set(["SUCCEEDED", "FAILED", "CANCELLED"]);
const deckModes = new Set(["PRESENTATION", "BRIEFING"]);
const documentsModes = new Set(["FILE_QA", "PRESENTATION", "BRIEFING"]);
let accessToken = "";
let active;
let revision;
let pendingSubmission;
let historyCursor;

function mode() {
  return byId("launch").elements.mode.value;
}

function error(message = "") {
  byId("error").textContent = messages[message] || message;
  byId("error").hidden = !message;
}

async function request(path, options = {}) {
  const headers = new Headers(options.headers);
  if (accessToken) headers.set("Authorization", `Bearer ${accessToken}`);
  const response = await fetch(path, {...options, headers, cache: "no-store"});
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    if (response.status === 401) byId("access").hidden = false;
    const failure = new Error(body.code || `HTTP ${response.status}`);
    failure.status = response.status;
    throw failure;
  }
  return response;
}

async function json(path, options) {
  return (await request(path, options)).json();
}

function appendText(parent, type, text) {
  const node = document.createElement(type);
  node.textContent = text;
  parent.append(node);
  return node;
}

function refreshForm() {
  const selected = mode();
  byId("documents").hidden = !documentsModes.has(selected) || Boolean(revision);
  byId("revision").hidden = !revision;
  byId("revision-label").textContent = revision ? `修订任务 ${revision.id.slice(0, 8)}，沿用原任务证据` : "";
  byId("mode-hint").textContent = revision ? "写明要补充、删减或调整的内容。" : modeLabels[selected];
}

async function loadDocuments(selected = byId("document").value) {
  const documents = await json(`${base}/documents`);
  const select = byId("document");
  select.replaceChildren(new Option("选择工作区文档", ""));
  for (const doc of documents) select.add(new Option(`${doc.filename} · ${doc.chunks} 个片段`, doc.id));
  select.value = documents.some((doc) => doc.id === selected) ? selected : "";
}

async function loadHistory(append = false) {
  if (append && !historyCursor) return;
  const query = append ? `?before=${encodeURIComponent(historyCursor)}` : "";
  const items = await json(`${base}/runs${query}`);
  const list = byId("history");
  if (!append) list.replaceChildren();
  for (const run of items) {
    const row = document.createElement("li");
    const link = appendText(row, "a", run.question);
    link.href = `?run=${run.id}`;
    link.title = run.question;
    link.dataset.run = run.id;
    if (active?.id === run.id) link.setAttribute("aria-current", "page");
    link.addEventListener("click", async (event) => {
      event.preventDefault();
      try {
        const selected = await json(`${base}/runs/${run.id}`);
        restore(selected);
      } catch (failure) {
        error(failure.message);
      }
    });
    list.append(row);
  }
  historyCursor = items.length === 20 ? items.at(-1).id : null;
  byId("more-history").hidden = !historyCursor;
  byId("empty-history").hidden = Boolean(list.children.length);
}

async function bootstrap() {
  const workspace = await json(`${base}/workspace`);
  byId("access").hidden = true;
  byId("backend").textContent = workspace.backend === "live" ? "真实模型 · 公网检索" : "离线演示 · 固定资料";
  await Promise.all([loadDocuments(), loadHistory()]);
  const bookmarked = new URL(location.href).searchParams.get("run");
  if (bookmarked) restore(await json(`${base}/runs/${encodeURIComponent(bookmarked)}`));
}

function addPageReader(row, pageUrl) {
  const details = document.createElement("details");
  row.append(details);
  appendText(details, "summary", "核对整页原文");
  const content = appendText(details, "pre", "");
  details.addEventListener("toggle", async () => {
    if (!details.open || content.textContent) return;
    content.textContent = "正在读取…";
    try {
      const data = await json(pageUrl);
      content.textContent = data.text || "此页没有可提取的文字，可下载原文件查看。";
    } catch (failure) {
      details.open = false;
      content.textContent = "";
      error(failure.message);
    }
  });
}

function render(run) {
  if (active?.id !== run.id) return;
  active.run = run;
  byId("status").textContent = labels[run.status];
  byId("cancel").hidden = terminal.has(run.status);
  byId("run-question").textContent = run.question;
  const report = run.checkpoint.report;
  byId("waiting").hidden = run.status === "SUCCEEDED";
  byId("waiting").textContent = terminal.has(run.status) ? run.errorCode || labels[run.status] : stages[run.stage];
  byId("report").hidden = !report;
  if (!report) return;

  byId("artifact").hidden = run.status !== "SUCCEEDED" || !deckModes.has(run.mode);
  const findings = byId("findings");
  const questions = byId("open-questions");
  const sources = byId("sources");
  findings.replaceChildren();
  questions.replaceChildren();
  sources.replaceChildren();
  for (const finding of report.findings) {
    const line = appendText(findings, "li", finding.text);
    for (const id of finding.sourceIds) {
      const link = appendText(line, "a", `[${id}]`);
      link.className = "citation";
      link.href = `#source-${id}`;
    }
  }
  byId("questions").hidden = report.openQuestions.length === 0;
  report.openQuestions.forEach((question) => appendText(questions, "li", question));
  byId("evidence").hidden = run.checkpoint.sources.length === 0;
  for (const source of run.checkpoint.sources) {
    const row = appendText(sources, "li", `${source.id} · `);
    row.id = `source-${source.id}`;
    if (source.kind === "DOCUMENT") {
      appendText(row, "strong", `${source.title} · ${source.locator}`);
    } else {
      const link = appendText(row, "a", source.title);
      link.href = source.url;
      link.rel = "noreferrer";
      link.target = "_blank";
    }
    appendText(row, "p", source.excerpt);
    if (source.kind === "DOCUMENT" && source.pageUrl) addPageReader(row, source.pageUrl);
  }
}

function paintEvent(session, message) {
  if (active !== session || message.id <= session.cursor) return;
  session.cursor = message.id;
  const stage = stages[message.data.stage];
  const label = eventLabels[message.type];
  if (!label) return;
  const item = appendText(byId("events"), "li", stage ? `${label} · ${stage}` : label);
  const time = appendText(item, "time", new Date(message.createdAt).toLocaleTimeString("zh-CN"));
  time.dateTime = message.createdAt;
  if (message.type === "stage.started" && !terminal.has(session.run.status)) {
    byId("status").textContent = "执行中";
    byId("waiting").textContent = stage;
  }
}

async function readEvents(session, response) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  try {
    while (true) {
      const {done, value} = await reader.read();
      if (done) return;
      buffer += value;
      let boundary;
      while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
        const frame = buffer.slice(0, boundary.index);
        buffer = buffer.slice(boundary.index + boundary[0].length);
        const data = frame.split(/\r?\n/).filter((line) => line.startsWith("data:"))
          .map((line) => line.slice(5).replace(/^ /, "")).join("\n");
        if (data) paintEvent(session, JSON.parse(data));
      }
    }
  } finally {
    reader.releaseLock();
  }
}

async function follow(session) {
  const signal = session.controller.signal;
  while (!signal.aborted) {
    try {
      const response = await request(`${base}/runs/${session.id}/events`, {
        headers: {Accept: "text/event-stream", "Last-Event-ID": String(session.cursor)}, signal
      });
      await readEvents(session, response);
      if (signal.aborted) return;
      const latest = await json(`${base}/runs/${session.id}`, {signal});
      render(latest);
      error();
      if (terminal.has(latest.status)) return;
    } catch (failure) {
      if (signal.aborted) return;
      if (failure.status && failure.status < 500) {
        error(failure.message);
        return;
      }
      error("连接中断，正在尝试续读。");
    }
    await new Promise((resolve) => setTimeout(resolve, 1_000));
  }
}

function restore(run) {
  revision = undefined;
  byId("launch").elements.mode.value = run.mode;
  byId("document").value = run.documentId || "";
  byId("question").value = run.question;
  refreshForm();
  watch(run);
}

function watch(run) {
  active?.controller.abort();
  const session = {id: run.id, run, cursor: 0, controller: new AbortController()};
  active = session;
  error();
  byId("workspace").hidden = false;
  byId("events").replaceChildren();
  byId("run-id").textContent = run.id;
  const page = new URL(location.href);
  page.hash = "";
  page.searchParams.set("run", run.id);
  history.replaceState({}, "", page);
  byId("history").querySelectorAll("a").forEach((link) => {
    if (link.dataset.run === run.id) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  });
  render(run);
  follow(session);
}

byId("launch").addEventListener("submit", async (event) => {
  event.preventDefault();
  error();
  const documentId = !revision && documentsModes.has(mode()) ? byId("document").value || null : null;
  const body = JSON.stringify({question: byId("question").value.trim(), mode: mode(), documentId, parentId: revision?.id || null});
  if (pendingSubmission?.body !== body) pendingSubmission = {body, key: crypto.randomUUID()};
  byId("submit").disabled = true;
  try {
    const run = await json(`${base}/runs`, {
      method: "POST", headers: {"Content-Type": "application/json", "Idempotency-Key": pendingSubmission.key}, body
    });
    pendingSubmission = undefined;
    revision = undefined;
    refreshForm();
    watch(run);
    await loadHistory();
  } catch (failure) {
    error(failure.message);
  } finally {
    byId("submit").disabled = false;
  }
});

byId("modes").addEventListener("change", () => {
  if (revision?.mode !== mode()) revision = undefined;
  refreshForm();
});
byId("sample").addEventListener("click", async (event) => {
  event.target.disabled = true;
  try {
    const doc = await json(`${base}/documents/sample`, {method: "POST"});
    await loadDocuments(doc.id);
    byId("question").value = "Atlas 客户支持试点的范围、审核与回退条件是什么？";
    error();
  } catch (failure) {
    error(failure.message);
  } finally {
    event.target.disabled = false;
  }
});
byId("file").addEventListener("change", async (event) => {
  const input = event.target;
  if (!input.files.length) return;
  const upload = new FormData();
  upload.append("file", input.files[0]);
  try {
    const doc = await json(`${base}/documents`, {method: "POST", body: upload});
    await loadDocuments(doc.id);
    error();
  } catch (failure) {
    error(failure.message);
  } finally {
    input.value = "";
  }
});
byId("cancel").addEventListener("click", async () => {
  try {
    render(await json(`${base}/runs/${active.id}/cancel`, {method: "POST"}));
  } catch (failure) {
    error(failure.message);
  }
});
byId("download").addEventListener("click", async () => {
  const {id} = active;
  try {
    const file = await request(`${base}/runs/${id}/presentation`);
    const url = URL.createObjectURL(await file.blob());
    const link = document.createElement("a");
    link.href = url;
    link.download = `deepwork-${id}.pptx`;
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 30_000);
  } catch (failure) {
    error(failure.message);
  }
});
byId("revise").addEventListener("click", () => {
  revision = {id: active.id, mode: active.run.mode};
  byId("launch").elements.mode.value = revision.mode;
  byId("question").value = "";
  refreshForm();
  byId("question").focus();
});
byId("discard-revision").addEventListener("click", () => {
  revision = undefined;
  refreshForm();
});
byId("more-history").addEventListener("click", (event) => {
  event.target.disabled = true;
  loadHistory(true).catch((failure) => error(failure.message)).finally(() => {
    event.target.disabled = false;
  });
});
byId("reset").addEventListener("click", () => {
  active?.controller.abort();
  active = undefined;
  revision = undefined;
  byId("workspace").hidden = true;
  history.replaceState({}, "", location.pathname);
  byId("history").querySelectorAll("[aria-current]").forEach((link) => link.removeAttribute("aria-current"));
  byId("question").focus();
  refreshForm();
});
byId("access").addEventListener("submit", (event) => {
  event.preventDefault();
  accessToken = byId("token").value.trim();
  bootstrap().then(() => error()).catch((failure) => error(failure.message));
});
refreshForm();
bootstrap().catch((failure) => error(failure.message));
