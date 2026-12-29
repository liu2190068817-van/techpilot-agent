# TechPilot · 企业级研发知识库与工具编排 AI Agent 平台

<p align="center">
  <b>Java 21 · Spring Boot 3 · PostgreSQL pgvector · Redis 7 · Vue 3 + TypeScript</b><br/>
  面向研发与运维团队的轻量级企业 AI Agent 工程落地平台：混合检索 RAG（RRF + 部门权限隔离 + 拒答防幻觉）+ ReAct 多步工具编排与安全护栏 + Redis 滑动窗口摘要记忆 + SSE 独立线程池流式输出 + 全链路 Trace 可观测性 + 30 条离线量化评测闭环。
</p>

---

## 一、系统架构图

```mermaid
flowchart LR
    U["Vue 3 + TS 研发工作台<br/>(SSE 流式 / 引用弹窗 / 观测面板)"] -->|POST /api/chat/stream| API["ChatController<br/>(SseEmitter)"]
    API -->|异步投递，隔离 Tomcat 线程| POOL["llmExecutor 独立线程池"]
    POOL --> ORCH["AgentOrchestrator<br/>(ReAct 多步循环 / maxSteps 护栏)"]

    ORCH <-->|滑动窗口 + 摘要压缩| REDIS[("Redis 7<br/>会话记忆 & TTL")]
    ORCH <-->|OpenAI 兼容 HTTP 协议| LLM["大语言模型 API<br/>(阿里云百炼 / DeepSeek / OpenAI)"]
    ORCH -->|JSON Schema 校验 + 超时熔断| TOOLS["ToolRegistryAndExecutor<br/>(toolExecutor 线程池)"]

    TOOLS --> T1["search_knowledge_base<br/>混合检索 RAG"]
    TOOLS --> T2["query_service_metrics<br/>微服务指标查询"]
    TOOLS --> T3["create_ops_ticket<br/>运维工单落库"]

    T1 --> PG[("PostgreSQL 16 + pgvector<br/>HNSW 向量 + GIN 全文 + 业务表 + Trace")]
    T2 --> PG
    T3 --> PG
    ORCH -->|持久化 TTFT / Token / 拒答| PG
```

---

## 二、核心工程亮点

1. **企业级混合检索 RAG 管线（双路召回 + RRF + 权限隔离 + 拒答门控）**
   - 支持 Markdown / PDF / TXT 上传，采用 **标题感知 + 段落递归切分（带 Overlap 重叠窗口）**。
   - 基于单库 `pgvector` 实现 **向量余弦相似度检索 + 中英文混合分词全文检索（`tsvector`）** 双路召回，并通过 **RRF（Reciprocal Rank Fusion）** 融合排序，兼顾语义理解与精确错误码（如 `ERR_REDIS_LOCK_TIMEOUT`）命中。
   - **部门级 Pre-filtering 权限隔离**：在 SQL 召回阶段按部门命名空间过滤，杜绝跨部门越权泄露。
   - **双门控拒答防幻觉**：相关性低于安全阈值直接拒答，正常回答附带 `[1][2]` 原文切片溯源。
2. **ReAct 多步工具编排与 3 重安全护栏**
   - 注册 3 个确定性业务工具（企业知识库检索、生产微服务实时指标查询、运维工单创建），支持多跳自主串联（例如：查 `order-service` 告警 → 查排障 SOP → 自动建 P1 工单）。
   - 内置 **JSON Schema 强校验**（拦截幻觉入参）、**最大步数上限**（防死循环烧 Token）、**独立工具线程池 + 超时熔断与降级兜底**。
3. **Redis 多轮会话记忆与 Token 预算治理**
   - 基于 Redis 实现 **滑动窗口（保留近期原文）+ 超窗历史自动摘要压缩 + 24h TTL**，解决长对话上下文爆炸与成本失控。
4. **SSE 全链路流式输出与慢 IO 线程隔离**
   - 通过 `SseEmitter` 实时推送思考轨迹、工具调用入参/耗时、命中引用与流式打字机正文；大模型推理与工具执行均运行在独立异步线程池，避免慢 IO 拖垮 Web 容器。
5. **全链路可观测性（Agent Trace）与 30 条离线量化评测闭环**
   - 持久化采集每次调用的 **TTFT 首字延迟、总耗时、步数、工具清单、拒答标记与估算 Token**，前端提供可视化监控大盘。
   - 提供 `eval/eval_dataset.json`（30 条基准题）与 `eval/run_eval.py`，自动化对比 **`direct` vs `vector_rag` vs `hybrid_rag` vs `hybrid_agent`**。

---

## 三、离线评测对比（30 条基准测试集 · 实测数据）

> 评测环境：阿里云百炼 `qwen-plus` + `text-embedding-v3` (1024 维) + 本地 Docker `pgvector/pgvector:pg16` + Redis 7；评测脚本：[eval/run_eval.ps1](eval/run_eval.ps1) / [eval/run_eval.py](eval/run_eval.py)，完整报告见 [eval/eval_report.md](eval/eval_report.md)。

| 评测模式 | Recall@4 切片命中率 | 关键事实回答准确率 | 幻觉/越权拒答率 | 平均 TTFT (ms) | 平均总耗时 (ms) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `direct`（纯大模型直出） | - | 66.7% | 0.0% | 276 | 15,538 |
| `vector_rag`（单路向量检索） | 83.3% | 83.3% | 0.0% | 501 | 6,643 |
| **`hybrid_rag`（混合+RRF+权限过滤+拒答阈值）** | **83.3%** | **83.3%** | **90.0%** | **349** | **1,719** |
| **`hybrid_agent`（ReAct 多跳工具编排，8 题）** | - | **75.0%** | - | 15,721 | 15,721 |

**核心实测结论：**
- **防幻觉与越权拦截质变**：通过基于实测余弦分布校准的**双门控拒答策略**（向量阈值 `0.58` + 强关键词精确命中例外）与 SQL 层部门 Pre-filtering，幻觉/越权拒答率由 `0.0%` 提升至 **`90.0%`**，且被拦截请求在检索层 **135ms–325ms 毫秒级返回**，不消耗 Chat Token；
- **端到端延迟与成本大幅下降**：`hybrid_rag` 相比 `vector_rag`，平均 TTFT 降低 **30.3%**（501ms → 349ms），平均总耗时降低 **74.1%**（6,643ms → 1,719ms）；
- **多跳业务闭环验证**：`hybrid_agent` 在 8 条生产运维联动场景下实现 **75.0%** 工具+事实双命中，自动完成“查 `order-service` 异常指标 → 查分布式锁排障 SOP → 自动创建 P1 运维工单落库”全链路闭环。

---

## 四、本地快速启动

### 1. 启动 PostgreSQL (`pgvector`) 与 Redis
```powershell
docker compose up -d
```
确保本机 Redis 7 已在 `localhost:6379` 运行。

### 2. 配置大模型 API Key（本地隔离，不入 Git）
复制配置模板并填入真实 API Key（默认适配阿里云百炼 `qwen-plus` + `text-embedding-v3`，也可通过 `base-url` 切换 DeepSeek / 智谱 / OpenAI）：
```powershell
Copy-Item backend/src/main/resources/application-local.yml.example backend/src/main/resources/application-local.yml
```

### 3. 启动后端（Java 21 + Spring Boot 3）
```powershell
cd backend
mvn spring-boot:run
```

### 4. 启动前端（Vue 3 + TypeScript）
```powershell
cd frontend
pnpm install
pnpm dev
```
访问 `http://localhost:5173`，可在「知识库与混合检索」页上传 `sample-docs/` 下的示例企业文档，或直接运行评测脚本一键导入并跑分：
```powershell
python eval/run_eval.py --ingest-samples
```

---

## 五、生产演进方向（Enterprise Roadmap）
- **检索重排**：在 RRF 融合后增加 Cross-Encoder Rerank 模型进一步提升 Top-K 精度；
- **多模型路由网关**：引入独立 AI Gateway，按问题复杂度动态路由大小模型并按部门统计 Token 账单；
- **高危动作二次确认（Human-in-the-loop）**：对发版回滚、核心配置变更等写操作增加前端人工审批流。
