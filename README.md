# Deepwork Agent

**一个能恢复执行、能追溯证据的 AI 工作流平台。** 从公开资料和本地文档检索、问答、生成研究报告，再交付可编辑的 PowerPoint。所有任务共用持久化状态机、幂等提交和可回放的执行时间线。

[三分钟体验](#三分钟体验) · [核心能力](#核心能力) · [架构与工程取舍](#架构与工程取舍) · [接口与接入](#接口与接入) · [验证](#验证)

## 三分钟体验

需要 **JDK 21** 与 **Maven 3.9**。首次构建下载 Maven 依赖，演示运行使用本地 H2 文件和内置资料。

```bash
mvn -B -ntp clean package
java -jar target/deepwork-agent-2.0.0.jar
```

1. 打开 [研究工作台](http://127.0.0.1:8080)，选「研究简报」，点击「载入示例」。
2. 启动任务。看执行时间线依次经过文档检索、公开检索、报告综合和 PPTX 生成。
3. 在报告中点击 `[S1]` 回查原始片段，下载 PPTX。刷新页面后，同一个任务、事件和产物仍可读回。

![Deepwork 研究简报工作台，展示执行时间线、文档与公开资料引用及 PPTX 下载](docs/images/workbench.jpg)

## 核心能力

| 能力 | 能现场验证什么 | 源码入口 |
| --- | --- | --- |
| **深度研究和联网问答** | 研究最多规划 4 条互补查询，问答走单查询。报告按条关联来源，证据不足写入待核实项。 | [WorkflowExecutor](src/main/java/io/github/aniwar1/deepwork/runtime/WorkflowExecutor.java) |
| **文档问答** | 上传 PDF、DOCX、Markdown、TXT、CSV、JSON 或 XML。读取选中文档的片段，使用中英文 BM25 检索，回查页码、正文块或小节；原文件也可下载。 | [DocumentLibrary](src/main/java/io/github/aniwar1/deepwork/runtime/DocumentLibrary.java)、[PassageRanker](src/main/java/io/github/aniwar1/deepwork/runtime/PassageRanker.java) |
| **任务恢复与审计** | 阶段状态和事件原子提交；重连按游标补读，租约过期由 worker 重领，旧 worker 写回被拒。取消进入终态，历史任务可归档。 | [ResearchStore](src/main/java/io/github/aniwar1/deepwork/runtime/ResearchStore.java)、[ResearchController](src/main/java/io/github/aniwar1/deepwork/runtime/ResearchController.java) |
| **可编辑 PPTX 与版本链** | 下载含结论、引用和待核实项的幻灯片。修订新建任务并沿用原证据，旧文件及其 SHA-256 可继续核对。 | [SlideDeckRenderer](src/main/java/io/github/aniwar1/deepwork/runtime/SlideDeckRenderer.java) |
| **Agent 协作与外部代理接入** | 规划、文档检索、公开检索、综合和渲染沿同一任务交接，每步在事件中记录角色；外部 Agent 可通过 A2A 提交任务、查询产物、取消。 | [A2aController](src/main/java/io/github/aniwar1/deepwork/runtime/A2aController.java) |
| **离线演示与真实模型** | 两种模式共用工作流、数据库和 API。离线从内置公开材料与上传文档摘录，真实模式用 OpenAI 兼容模型组织报告，Tavily 提供公开搜索。 | [ResearchBackend](src/main/java/io/github/aniwar1/deepwork/runtime/ResearchBackend.java)、[LiveResearchBackend](src/main/java/io/github/aniwar1/deepwork/runtime/LiveResearchBackend.java) |

## 架构与工程取舍

```text
Workbench / REST / A2A
          │
          ├── 上传文档 ──> 原件 + 带定位的文本片段
          │
          └── 提交任务 ──> H2 任务快照 + 事件日志
                                  │
                     worker 认领 leaseToken
                                  │
            PLAN ──> [DOCUMENT_SEARCH] ──> [COLLECT × N]
                                  │
                     SYNTHESIZE ──> [RENDER]
                                  │
              检查点 + 事件 + PPTX 原子提交
                                  │
              任务快照 / SSE 回放 / 产物下载
```

### 执行语义

| 工程问题 | 实现与边界 |
| --- | --- |
| **响应丢失后重试提交** | 唯一键绑定问题、模式、文档、父任务和后端，同内容返回原任务。键未变且内容变化时返回 `409`。A2A 的 `messageId` 单独映射到幂等键。 |
| **上游调用与数据库事务** | 先持锁认领任务和计入预算，再在事务外调用上游。提交检查状态、租约令牌与时效。进程若在调用后、提交前退出，未完成的外部调用可能重做，已提交的步骤可以直接复用。 |
| **成本和失败管理** | 默认 2 个 worker，单任务最多 8 次公开查询尝试，每个步骤最多 3 次执行。网络、限流和上游 5xx 按退避重试，确定性上游拒绝直接失败。 |
| **证据和数据归属** | 文档检索限定所选文件，文件被任务引用时拒绝删除。报告中的引用 ID 必须存在于任务快照；引用存在性与结论是否得到充分支持仍需分别核查。 |
| **产物交付的一致性** | PPTX 内容、哈希、终态及产物事件同事务提交。修订沿父任务接续并产生新产物。归档只影响任务历史列表，链接、原产物与幂等记录保留。 |

### 运行范围

- Java 21、Spring Boot、H2、Reactor、PDFBox 和 Apache POI。默认用于单进程、单工作区，H2 文件保存在 `./data/research.mv.db`。文档检索按单文件做 BM25；PDF 提取文本层。
- `BRIEFING` 编排本进程内的角色步骤。外部 A2A 入口支持新任务异步提交、查询和取消，Workbench 用应用自己的 SSE 接口订阅。[A2A v0.3 JSON-RPC 规范](https://a2a-protocol.org/v0.3.0/specification/)
- `DEEPWORK_BACKEND=live` 时，模型收到研究问题和选中的证据片段，Tavily 收到公开查询。真实服务使用工作区 Bearer 令牌；本机演示默认监听 `127.0.0.1`。
- v2 更换了原有 MySQL、Redis、MinIO 和 PgVector 运行栈，API 从工作台及 `/api/v1` 进入。前一版研究原型的 H2 任务和事件可直接读取，旧 MySQL 会话库需自行导出使用。

## 接口与接入

### REST 和 SSE

| 操作 | HTTP |
| --- | --- |
| 创建 / 历史 / 快照 | `POST /api/v1/runs`（带 `Idempotency-Key`）、`GET /api/v1/runs?before={id}`、`GET /api/v1/runs/{id}` |
| 订阅 / 取消 / 归档 | `GET /api/v1/runs/{id}/events`（带 `Last-Event-ID`）、`POST /api/v1/runs/{id}/cancel`、`DELETE /api/v1/runs/{id}` |
| PPT 产物 / 修订 | `GET /api/v1/runs/{id}/presentation`；新建同模式任务时传 `parentId` |
| 文件和原始证据 | `POST /api/v1/documents`（multipart `file`）、`GET /api/v1/documents`、`GET /api/v1/documents/{id}/file`、`GET /api/v1/documents/{id}/chunks/{ordinal}`、`DELETE /api/v1/documents/{id}` |

```bash
BASE=http://127.0.0.1:8080/api/v1
curl -i "$BASE/runs" \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-research-1' \
  -d '{"question":"如何让长时 AI 任务在断线与重试后可靠接续？","mode":"RESEARCH"}'
```

首次提交返回 `202`，重放同一请求返回 `200`。从响应体取 `id` 作为 `RUN_ID`，从第一条流的事件中取数字 `id` 作为 `EVENT_ID`。

```bash
curl -N "$BASE/runs/$RUN_ID/events"
curl -N -H "Last-Event-ID: $EVENT_ID" "$BASE/runs/$RUN_ID/events"
```

`mode` 可选 `RESEARCH`、`WEB_QA`、`FILE_QA`、`PRESENTATION`、`BRIEFING`。文件问答和研究简报需传 `documentId`；PPT 生成可选择文档，也可走公开检索。

### 核对 PDF 引用

上传带文字层的 PDF，再以返回的文档 ID 创建 `FILE_QA` 任务。展开工作台证据下的“核对整页原文”，可以对照被引用段落前后的内容。通过 API 时，PDF 证据的 `url` 返回检索片段，`pageUrl` 返回来源页全文。例如读取第 2 页：

```bash
curl -H "Authorization: Bearer $WORKSPACE_TOKEN" "$BASE/documents/$DOCUMENT_ID/pages/2"
```

结果包含 `documentId`、从 1 起算的 `page`、`pageCount` 与文字层内容 `text`。页码保留原件的物理顺序，混合文档中的空白页、纯图页返回空文本。全文件均无可检索文字时，上传仍返回 `DOCUMENT_HAS_NO_TEXT`。

### A2A

通过 `/.well-known/agent-card.json` 发现 Agent。向 `/a2a` 发送以下 JSON，使用返回的任务 `id` 调用 `tasks/get`；仍在运行的任务可调用 `tasks/cancel`。

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "message/send",
  "params": {
    "message": {
      "kind": "message",
      "role": "user",
      "messageId": "interview-a2a-1",
      "parts": [{"kind": "text", "text": "SSE 断线后如何回放事件？"}]
    },
    "metadata": {"mode": "WEB_QA"}
  }
}
```

### 真实模型配置

| 环境变量 | 用途 |
| --- | --- |
| `DEEPWORK_BACKEND=live` | 启用真实模型与搜索 |
| `DEEPWORK_ACCESS_TOKEN` | 工作区访问令牌，在工作台输入或在 API 请求带 `Authorization: Bearer …` |
| `DEEPWORK_MODEL_API_KEY`、`TAVILY_API_KEY` | 模型和公开检索服务的凭据 |
| `DEEPWORK_MODEL_BASE_URL`、`DEEPWORK_MODEL` | 含 `/v1` 的 OpenAI 兼容基址、支持 JSON 输出的模型名称 |
| `DEEPWORK_SEARCH_BASE_URL`、`DEEPWORK_PUBLIC_URL` | 可选搜索服务基址和反向代理后的 A2A 公共地址 |

演示模式的报告由已检索片段组成，PPT 修订可体验版本链。理解自然语言修改要求并重写内容使用真实模型模式。

## 验证

```bash
mvn -B -ntp clean verify
node --check src/main/resources/static/js/workbench.js
```

- [任务存储测试](src/test/java/io/github/aniwar1/deepwork/runtime/ResearchStoreTest.java) 验证并发去重、过期租约、文件库重开、预算与取消竞争。
- [HTTP 回放测试](src/test/java/io/github/aniwar1/deepwork/runtime/ResearchHttpTest.java) 验证 API 鉴权、幂等与 SSE 游标。
- [工作区端到端测试](src/test/java/io/github/aniwar1/deepwork/runtime/WorkspaceHttpTest.java) 验证文档隔离、证据定位、PowerPoint 可解析、修订完整性和 A2A 调用。
- [文档解析测试](src/test/java/io/github/aniwar1/deepwork/runtime/DocumentLibraryTest.java) 使用真实生成的 PDF 和 DOCX 验证定位与原件回读。
- [真实模式契约测试](src/test/java/io/github/aniwar1/deepwork/runtime/LiveWorkflowHttpTest.java) 启动本地 HTTP 上游，经真实适配器跑完规划、搜索和综合。真实供应商接入需使用对应账户和配置。

面试时可以先看 `ResearchStore.claim / complete` 的事务条件，再用「研究简报」验证文档、公开数据和报告如何交给下一个阶段。
