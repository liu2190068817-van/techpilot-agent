# TechPilot 开发过程记录（DEV_LOG）

> 本文件按阶段记录每一步做了什么、核心文件位置、架构设计取舍与验证结果，专门用于后续写简历与面试深度复盘。

---

## 阶段 0：工程骨架、基础设施与标准 OpenAI 兼容协议层

### 做了什么
1. 初始化项目目录 `D:\Java后端项目\techpilot-agent`，配置 `.gitignore` 严格屏蔽 `application-local.yml` 与 `.env`，杜绝 API Key 泄露。
2. 编写 `docker-compose.yml` 与 `docker/init.sql`，单容器启动 `pgvector/pgvector:pg16`，初始化 5 张核心表：
   - `kb_document`（知识库文档元数据，含 `department` 部门权限）
   - `kb_chunk`（文档切片表，含 `vector(1024)` HNSW 向量索引 + `tsvector` GIN 全文索引 + `department` 权限索引）
   - `service_incident_metric`（微服务实时运行指标表，预置 5 个核心微服务演示数据）
   - `ops_ticket`（运维故障工单表）
   - `agent_trace_log`（Agent 全链路调用可观测性日志表）
3. 搭建 Spring Boot 3.4.3 + Java 21 后端工程（`backend/pom.xml`），引入 `web`、`jdbc`、`data-redis`、`postgresql`、`pdfbox`、`json-schema-validator`。
4. 手写零黑盒的 `OpenAiCompatibleClient.java`（基于 JDK 21 `java.net.http.HttpClient`），原生支持同步 Chat（带 Function Calling `tools`）、SSE 流式 `streamChat`（逐 token 回调）及批量 Embedding（自动按 10 条/批分片适配阿里云百炼 `text-embedding-v3` 限制）。

### 面试设计取舍
- **为什么选 `pgvector` 而不是 Milvus + ES？**：在中小规模企业知识库（万~十万级切片）下，PostgreSQL 单库即可同时完成业务事务、HNSW 向量检索、GIN 全文检索与 SQL 权限过滤，零数据同步一致性问题，大幅降低运维复杂度。
- **为什么手写 OpenAI 兼容 HTTP 客户端而不是直接套 Spring AI？**：透明可控，能够精准掌控 ReAct 多步循环、SSE 解析、超时与重试策略，避免被框架黑盒封装限制。

---

## 阶段 1：企业级混合检索 RAG 管线（双路召回 + RRF + 权限过滤 + 拒答防幻觉）

### 做了什么
1. `DocumentParser.java`：支持 Markdown / TXT / PDF（Apache PDFBox 3.0）解析。
2. `TextChunker.java`：实现 **Markdown 标题感知 + 段落递归切分 + Overlap 重叠窗口**（默认 500 字 + 80 字重叠），避免跨段落语义割裂，同时保留章节标题增强向量语义。
3. `ChineseTextTokenizer.java`：零外部插件实现中英文混合分词——保留精确英文错误码（如 `ERR_REDIS_LOCK_TIMEOUT`）、服务名与配置项，同时对中文提取 bigram，让 PostgreSQL 原生 `simple` 分词器具备高精度中文与错误码全文检索能力。
4. `HybridRagService.java`：
   - **双路召回**：`vectorSearchOnly`（余弦距离 `<=>`）+ `ftsSearchOnly`（`ts_rank_cd`）；
   - **部门级 Pre-filtering 权限隔离**：在检索 SQL 的 `WHERE` 阶段即过滤 `department = 'all' OR department = ?`，防止越权召回；
   - **RRF 倒数排名融合**：`score(d) = Σ 1 / (k + rank_i(d))`（`k=60`），让向量与关键词双路均命中的切片显著提权；
   - **双门控拒答阈值**：当最高向量相似度与关键词分同时偏低或 RRF 低于安全阈值时，直接触发拒答防幻觉。

---

## 阶段 2：ReAct 多步工具编排与工程安全护栏

### 做了什么
1. 注册 3 个贴近真实研发运维场景的确定性工具：
   - `KnowledgeSearchTool`（`search_knowledge_base`）：调用混合检索 RAG 并返回带编号切片与拒答信号；
   - `ServiceMetricsQueryTool`（`query_service_metrics`）：查询生产微服务错误率、P99 延迟、QPS 与活动告警；
   - `CreateOpsTicketTool`（`create_ops_ticket`）：向 `ops_ticket` 表创建真实工单并返回 `TP-xxx` 工单号。
2. `ToolRegistryAndExecutor.java` 落地 3 重工程安全护栏：
   - **JSON Schema 强校验**（`networknt/json-schema-validator`）：拦截大模型幻觉出的非法枚举值（如 `severity: P99`）、缺失必填参数或多余字段；
   - **独立工具线程池 + 单工具超时熔断**（默认 8 秒 `CompletableFuture.orTimeout`）；
   - **异常降级兜底**：超时或异常时返回结构化 `[GUARDRAIL_TIMEOUT]` / `[GUARDRAIL_FALLBACK]` 提示，不让单工具故障拖垮整个 Agent 对话。
3. `AgentOrchestrator.java` 实现 ReAct 多步循环，内置 **最大步数上限（`maxSteps = 5`）** 防止模型陷入死循环无限烧 Token，并同时暴露 `direct` / `vector_rag` / `hybrid_rag` / `hybrid_agent` 四种模式供离线评测对比。

---

## 阶段 3：Redis 会话记忆治理、SSE 全链路流式、可观测性与精致 Vue 3 前端

### 做了什么
1. `ConversationMemoryService.java`：基于 Redis `List` + `String` 实现 **滑动窗口（保留最近 6 条原文）+ 自动摘要压缩（达到 10 条触发）+ 24 小时 TTL**，有效控制长对话上下文窗口与 Token 成本。
2. `AsyncConfig.java` + `ChatController.java`：通过 `SseEmitter` 实时推送 `thought` / `tool_call` / `tool_result` / `citations` / `token` / `done` 全链路事件；推理任务统一投递至独立 `llmExecutor` 异步线程池，彻底隔离慢 IO 与 Tomcat Servlet 线程。
3. `AgentTraceRepository.java` + `OpsController.java`：持久化记录每次调用的 **TTFT 首字延迟、总耗时、步数、工具清单、是否拒答与估算 Token**。
4. `frontend/`（Vue 3 + TypeScript + Vite）：打造暗色现代企业 AI 研发工作台，包含 4 大视图：
   - **AI 研发助手**：SSE 流式 Markdown 渲染、可折叠 ReAct 工具调用轨迹面板、可点击 `[1][2]` 原文切片引用弹窗、部门权限切换与 Redis 会话管理；
   - **知识库与混合检索**：文档上传（带部门权限）、切片管理、混合检索调试器（可视化展示 Vector / FTS / RRF 分数与拒答状态）；
   - **微服务状态与工单**：实时微服务健康大盘 + 运维工单表（与 Agent 建单工具实时联动）；
   - **调用观测 (Trace)**：5 项核心 KPI 卡片 + 全链路 Trace 日志表。

---

## 阶段 4：示例企业文档、30 条离线评测套件与文档收尾

### 做了什么
1. 在 `sample-docs/` 下编写 4 份高度仿真的企业研发/运维/安全规范文档，覆盖 `all / backend / sre / security` 四个权限域。
2. 在 `eval/eval_dataset.json` 构建 30 条基准测试集（12 条精确规范/错误码 RAG 问答 + 8 条多跳工具联动场景 + 10 条诱导幻觉与跨部门越权拒答边界）。
3. 编写零外部依赖 Python 自动化评测脚本 `eval/run_eval.py`，一键导入文档、对比跑分并生成 `eval/eval_report.md`。
4. 编写核心单元测试（`TextChunkerTest`、`HybridRrfFusionTest`、`ToolGuardrailTest`）与带 Mermaid 架构图的 `README.md`。

---

## 阶段 5：真实联调、双门控阈值校准与 30 条离线评测实测结果（2026-12-29）

### 实测排障与工程调优记录（高频面试谈资）
1. **环境变量命名冲突排查**：本机全局 `DB_USERNAME=root` 覆盖了 Spring Boot 默认值导致连 `pgvector` 报认证失败，将配置项隔离为 `TECHPILOT_DB_*` 彻底解决。
2. **基于实测余弦分分布校准双门控拒答阈值**：
   - 首轮实测发现 `text-embedding-v3` 对无关中文问题余弦相似度在 `0.50–0.53` 之间，原阈值 `0.42` 偏低且普通中文词命中 `tsvector` 会误放行；
   - 将向量阈值上调至 `0.58`，并收紧关键词放行条件为 `ftsScore >= 1.0`（仅允许精确错误码/强技术词命中放行），二次实测拒答率由 `0.0%` 跃升至 **`90.0%`**，拦截延迟仅 **135–325ms**。

### 30 条基准集实测指标汇总
- `direct`：关键事实准确率 66.7%，拒答率 0.0%，平均 TTFT 276ms，平均总耗时 15,538ms；
- `vector_rag`：Recall@4 83.3%，准确率 83.3%，拒答率 0.0%，平均 TTFT 501ms，平均总耗时 6,643ms；
- `hybrid_rag`：Recall@4 **83.3%**，准确率 **83.3%**，拒答率 **90.0%**，平均 TTFT **349ms**（较 `vector_rag` 降 30.3%），平均总耗时 **1,719ms**（较 `vector_rag` 降 74.1%）；
- `hybrid_agent`（8 条多跳运维联动）：综合成功率 **75.0%**，自动落库 4 张 P1 运维工单，`agent_trace_log` 完整采集 8 次调用、22 步推理与 41,453 Token。

---

## 阶段 6：后端升级为 Python 3.12 + FastAPI + LangGraph 主流 AI Agent 架构（2026-12-29）

### 做了什么
1. 使用 `uv` 搭建 Python 3.12 虚拟环境，全面替换为 **FastAPI + LangGraph + Pydantic v2 + OpenAI Python SDK + `psycopg3` + `redis-py`** 后端（零破坏兼容既有 Vue 3 前端、Docker `pgvector` 5 张表、Redis 7 与 30 条评测脚本）。
2. 核心架构文件（极其精炼，7 个核心模块即可读透全栈）：
   - `backend/app/config.py`：`pydantic-settings` 强类型配置管理（`.env` 本地隔离）；
   - `backend/app/llm.py`：OpenAI Python SDK 兼容层（支持同步 Tool Calls、流式 `stream_chat` 与 DashScope 10 条/批向量分片）；
   - `backend/app/rag.py`：标题感知递归切分 + 中英文错误码分词 + `pgvector` 双路召回 + RRF 融合 + 部门 Pre-filtering + 校准后双门控拒答（`0.58` / `fts >= 1.0`）；
   - `backend/app/tools.py`：3 个确定性业务工具 + **Pydantic v2 (`extra="forbid"`) 严格参数护栏** + 独立线程池 8s 超时熔断降级；
   - `backend/app/memory.py`：Redis 滑动窗口（6 条）+ 超窗历史摘要压缩（10 条触发）+ 24h TTL；
   - `backend/app/agent.py`：**LangGraph `StateGraph`** 显式状态机编排（`plan_node ⇄ tool_node → force_finalize_node`，条件边强制 `max_steps=5` 护栏）；
   - `backend/app/main.py`：FastAPI 异步路由 + `StreamingResponse` SSE 全链路流式推送（`asyncio.to_thread` + `asyncio.Queue` 隔离慢 IO）。
3. 自动化验证：`uv run pytest -v`（3/3 核心单测全部 PASS）+ 真实 FastAPI + LangGraph + pgvector + Redis 端到端冒烟测试通过。
