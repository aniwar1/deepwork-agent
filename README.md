# Deepwork Agent

**可恢复、可审计的 AI 研究任务编排器。** 提交一个问题，从规划、分步检索到报告交付。浏览器断线后按事件游标补读，进程重启后从持久化检查点接续，报告结论可以逐条回查引用来源。

[三分钟体验](#三分钟体验) · [核心能力](#核心能力) · [执行架构](#执行架构) · [验证方式](#验证方式)

## 核心能力

| 面试主题 | 可直接验证的行为 | 源码入口 |
| --- | --- | --- |
| **长任务断点恢复** | 规划、每次检索和报告分别提交检查点。租约过期后只重领中断的一步，带旧令牌的 worker 无法回写。 | [ResearchStore.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/ResearchStore.java) |
| **幂等提交和有序回放** | 同一幂等键和规范化输入返回原任务。并发提交只创建一条任务记录，参数变化返回 `409`。SSE 通过 `Last-Event-ID` 补读已提交事件。 | [ResearchController.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/ResearchController.java) |
| **可控的工具执行** | worker 并发可配，计划最多四条查询，每次检索最多四条候选来源。单任务最多八次检索尝试，重试有退避。取消后禁止在途结果覆盖终态。 | [ResearchWorker.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/ResearchWorker.java) |
| **结构化报告和证据链** | 来源按 URL 去重并分配稳定编号，每条结论的引用必须指向已持久化的来源。无可用来源时输出待核实项。 | [ResearchRun.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/ResearchRun.java) |
| **离线演示与真实检索** | 两种模式共用状态机、数据库和 HTTP 合同。演示使用固定资料，真实模式接 OpenAI 兼容模型与 Tavily。 | [ResearchBackend.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/ResearchBackend.java)、[LiveResearchBackend.java](src/main/java/cn/hollis/llm/mentor/agent/runtime/LiveResearchBackend.java) |

## 三分钟体验

准备 JDK 21 和 Maven 3.9。演示运行依赖 Java 和本地 H2 文件，首次构建需要下载 Maven 依赖。

```bash
mvn -B clean package
java -jar target/deepwork-agent-1.0.0-SNAPSHOT.jar
```

打开 [研究工作台](http://127.0.0.1:8080/workbench.html)，点击「启动演示」。左侧看规划和检索的执行记录，右侧点 `[S1]` 或 `[S2]` 回查摘录及原文。刷新页面会沿 URL 中的任务 ID 重新加载已有任务。演示固定研究「如何让长时 AI 任务在断线与重试后可靠接续」，换输入可用于观察幂等冲突。

![Deepwork 研究工作台。左侧显示已提交的事件，右侧展示报告和可点击引用。](docs/images/workbench.jpg)

用同一个请求重复执行以下命令，响应体中的 `id` 保持一致，首次返回 `202`，后续返回 `200`。保留幂等键并改变问题可观察 `409 IDEMPOTENCY_CONFLICT`。

```bash
BASE=http://127.0.0.1:8080/api/v1/research/runs

curl -i -X POST "$BASE" \
  -H 'Idempotency-Key: interview-demo-1' \
  -H 'Content-Type: application/json' \
  -d '{"question":"如何让长时 AI 任务在断线与重试后可靠接续？"}'
```

将响应里的 `id` 用作 `RUN_ID`。复制任一事件的数字 `id` 用作 `EVENT_ID`，即可检验续读顺序。

```bash
curl -N "$BASE/$RUN_ID/events"
curl -N -H "Last-Event-ID: $EVENT_ID" "$BASE/$RUN_ID/events"
curl "$BASE/$RUN_ID"
```

## 执行架构

```text
 POST /runs ──事务──> run.queued + 任务快照
                            │
                       worker 认领租约
                            │
         PLAN ──> COLLECT[0..n] ──> SYNTHESIZE ──> SUCCEEDED
                      │                  │
                      └───── 检查点 ─────┘
                            │
                  快照与对应事件原子提交
                            │
 GET /runs/{id} <── H2 ──> GET /runs/{id}/events（增量 SSE）
```

### 提交、执行和订阅各自恢复

1. **提交。** 数据库唯一键处理并发去重。幂等语义绑定后端模式与去除首尾空白的问题，便于客户端在响应超时后重试。
2. **执行。** worker 通过行锁认领可执行任务，获得带时限的写入令牌。外部调用在事务外进行，写回时检查任务状态、令牌和到期时间。检查点、任务状态和事件在同一事务提交。
3. **订阅。** SSE 只读事件表，事件 ID 单调递增但允许间隔。订阅结束也可以查询任务快照。取消转入终态后，在途请求可以结束，但结果不能提交到任务。

### 失败语义与边界

| 场景 | 系统行为 |
| --- | --- |
| worker 在写检查点之前退出 | 租约到期后重领该步。若上游请求已发出但结果尚未提交，外部查询可能重复一次或多次，受每步尝试次数和单任务预算约束。 |
| 响应超时、限流或上游 5xx | 短退避后重试，最多三次尝试。错误码写入任务快照和事件，响应不携带上游异常正文。 |
| 模型生成越界引用 | 阶段拒绝提交，按重试上限处理。校验保证引用编号存在，结论是否由来源充分支持仍需人工复核。 |
| 断流、重复连接、服务重启 | 客户端用最后已收到的事件 ID 补读。默认 H2 文件保存在 `./data/research.mv.db`，重启需从同一目录打开。 |

### 真实模型与外围能力

设置 `DEEPWORK_BACKEND=live`、`DEEPWORK_ACCESS_TOKEN`、`DEEPWORK_MODEL_API_KEY`、`TAVILY_API_KEY`，再运行同一个 JAR。可用 `DEEPWORK_MODEL_BASE_URL` 指定包含 `/v1` 的模型端点，`DEEPWORK_MODEL` 指定支持 JSON 对象输出的模型。API 请求携带 `Authorization: Bearer <DEEPWORK_ACCESS_TOKEN>`。离线工作台面向默认演示模式，真实模式用 HTTP API 或带鉴权的 API 客户端查看。

| 能力 | 代码中的实现 |
| --- | --- |
| 联网问答 | [WebSearchReactAgent](src/main/java/cn/hollis/llm/mentor/agent/agent/websearch/WebSearchReactAgent.java) 调用 MCP 搜索工具，并流式输出回答和引用。 |
| 文件问答 | [FileReactAgent](src/main/java/cn/hollis/llm/mentor/agent/agent/file/FileReactAgent.java) 结合文档分块、查询重写、扩展与 PgVector 元数据过滤。 |
| PPT 生成 | [PPTBuilderAgent](src/main/java/cn/hollis/llm/mentor/agent/agent/pptx/PPTBuilderAgent.java) 通过状态策略组织需求、大纲与渲染。[渲染入口](src/main/resources/python/render_ppt.py) 生成演示文稿。 |
| Agent 协作 | [OrchestratorAgent](src/main/java/cn/hollis/llm/mentor/agent/agent/a2a/OrchestratorAgent.java) 与 [A2A HTTP 入口](src/main/java/cn/hollis/llm/mentor/agent/agent/a2a/A2aController.java) 负责文件解析交接。 |

设置 `SPRING_PROFILES_ACTIVE=full` 可加载这些原有链路，对应入口在 [AgentController](src/main/java/cn/hollis/llm/mentor/agent/controller/AgentController.java)。依赖 MySQL、Redis、MinIO、PgVector 与模型供应商，连接变量见 [application-full.yml](src/main/resources/application-full.yml)，MySQL 初始化见 [ai_db.sql](src/main/resources/sql/ai_db.sql)。

当前运行边界为单工作空间、单服务进程和嵌入式数据库。默认监听回环地址，真实模式使用工作空间共享令牌。运行时支持进程内多个 worker，H2 文件模式按单进程部署。

## 验证方式

```bash
mvn -B clean verify
```

- [HTTP 集成测试](src/test/java/cn/hollis/llm/mentor/agent/runtime/ResearchHttpTest.java) 启动真实服务，验证鉴权、幂等、SSE 续读和报告引用。
- [持久化测试](src/test/java/cn/hollis/llm/mentor/agent/runtime/ResearchStoreTest.java) 覆盖并发提交、租约过期、文件库重新打开、旧 worker 写回被拒、取消竞争、退避及检索预算。
- [模型和检索适配测试](src/test/java/cn/hollis/llm/mentor/agent/runtime/LiveResearchBackendTest.java) 使用模拟 HTTP 上游验证请求契约、结构化输出和上游错误分类。
- 默认验证使用固定材料。真实模型、外部 Tavily 与 `full` profile 的基础设施需要各自的环境联调。

**面试代码阅读顺序**。先看 `ResearchStore.claim / complete` 的事务和令牌条件，再沿 `ResearchController.events` 看重放，最后用恢复测试检查外部请求已返回、数据库尚未提交的窗口。
