# TechPilot · 企业级研发知识库与工具编排 AI Agent 平台

<p align="center">
  <b>Python 3.12 · FastAPI · LangGraph · Pydantic v2 · PostgreSQL (pgvector) · Redis 7 · Vue 3 + TypeScript</b><br/>
  面向研发与运维团队的企业级 AI Agent 工程落地平台：混合检索 RAG（向量 + 全文 + RRF + 部门权限隔离 + 双门控拒答防幻觉）+ LangGraph 状态机 ReAct 多步工具编排与安全护栏 + Redis 滑动窗口摘要记忆 + SSE 异步流式输出 + 全链路 Trace 可观测性 + 30 条离线量化评测闭环。
</p>

---

## 一、系统架构图

```mermaid
flowchart LR
    U["Vue 3 + TS 研发工作台<br/>(SSE 流式 / 引用弹窗 / 观测面板)"] -->|POST /api/chat/stream| API["FastAPI<br/>(StreamingResponse SSE)"]
    API -->|asyncio.to_thread + Queue 隔离慢 IO| GRAPH["LangGraph StateGraph<br/>(plan_node ⇄ tool_node / max_steps 护栏)"]

    GRAPH <-->|滑动窗口 + 摘要压缩| REDIS[("Redis 7<br/>会话记忆 & TTL")]
    GRAPH <-->|OpenAI 兼容 SDK| LLM["大语言模型 API<br/>(阿里云百炼 / DeepSeek / OpenAI)"]
    GRAPH -->|Pydantic v2 强校验 + 超时熔断| TOOLS["ToolRegistryAndExecutor<br/>(ThreadPoolExecutor)"]

    TOOLS --> T1["search_knowledge_base<br/>混合检索 RAG"]
    TOOLS --> T2["query_service_metrics<br/>微服务指标查询"]
    TOOLS --> T3["create_ops_ticket<br/>运维工单落库"]

    T1 --> PG[("PostgreSQL 16 + pgvector<br/>HNSW 向量 + GIN 全文 + 业务表 + Trace")]
    T2 --> PG
    T3 --> PG
    GRAPH -->|持久化 TTFT / Token / 拒答| PG
```

---

## 二、核心工程亮点

1. **企业级混合检索 RAG 管线（双路召回 + RRF + 权限隔离 + 双门控拒答）**
   - 支持 Markdown / PDF（`pypdf`）/ TXT 上传，采用 **标题感知 + 段落递归切分（500 字 + 80 字 Overlap）**。
   - 基于单库 `pgvector` 实现 **1024 维 HNSW 向量余弦检索 + 中英文混合分词全文检索（`tsvector` GIN）** 双路召回，通过 **RRF（Reciprocal Rank Fusion）** 融合排序，兼顾语义理解与精确错误码（如 `ERR_REDIS_LOCK_TIMEOUT`）命中。
   - **SQL 层部门级 Pre-filtering 权限隔离**：召回阶段即按部门命名空间（`all / backend / sre / security`）过滤，杜绝跨部门越权泄露。
   - **双门控拒答防幻觉**：基于实测余弦分分布校准阈值（向量 `0.58` + 强关键词精确命中例外 `fts >= 1.0`），低于阈值在检索层毫秒级拒答，正常回答附带 `[1][2]` 原文切片溯源。
2. **LangGraph 状态机 ReAct 多步工具编排与 3 重安全护栏**
   - 基于 **LangGraph `StateGraph`** 显式编排 `plan_node` → `tool_node` → `force_finalize_node` 状态流转，注册 3 类确定性业务工具（企业知识库检索、生产微服务实时指标查询、运维工单落库），支持多跳自主串联。
   - 内置 **Pydantic v2 严格入参校验（`extra="forbid"`）** 拦截幻觉参数与越界枚举、**最大步数条件边护栏（`max_steps=5`）** 防死循环烧 Token、**独立线程池 + 8s 单工具超时熔断与降级兜底**。
3. **Redis 多轮会话记忆与 Token 预算治理**
   - 基于 Redis `List` + `String` 实现 **滑动窗口（保留最近 6 条原文）+ 超窗历史自动摘要压缩（达到 10 条触发）+ 24h TTL**，控制长对话上下文窗口与 Token 成本。
4. **FastAPI SSE 全链路流式输出、慢 IO 隔离与全链路可观测性**
   - 通过 `StreamingResponse` + `asyncio.Queue` 实时推送思考轨迹、工具入参/耗时、引用角标与流式正文；同步/阻塞推理通过 `asyncio.to_thread` 卸载至工作线程，不阻塞 FastAPI 事件循环。
   - 持久化采集 `agent_trace_log`（TTFT、总耗时、步数、工具清单、拒答标记与估算 Token），在 Vue 3 工作台可视化呈现。
5. **30 条离线量化评测闭环（实测对比数据）**

---

## 三、离线评测对比（30 条基准测试集 · 实测数据）

> 评测环境：阿里云百炼 `qwen-plus` + `text-embedding-v3` (1024 维) + Docker `pgvector/pgvector:pg16` + Redis 7；评测脚本：[eval/run_eval.py](eval/run_eval.py) / [eval/run_eval.ps1](eval/run_eval.ps1)，完整报告见 [eval/eval_report.md](eval/eval_report.md)。

| 评测模式 | Recall@4 切片命中率 | 关键事实回答准确率 | 幻觉/越权拒答率 | 平均 TTFT (ms) | 平均总耗时 (ms) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `direct`（纯大模型直出） | - | 66.7% | 0.0% | 276 | 15,538 |
| `vector_rag`（单路向量检索） | 83.3% | 83.3% | 0.0% | 501 | 6,643 |
| **`hybrid_rag`（混合+RRF+权限过滤+拒答阈值）** | **83.3%** | **83.3%** | **90.0%** | **349** | **1,719** |
| **`hybrid_agent`（LangGraph ReAct 多跳，8 题）** | - | **75.0%** | - | 15,721 | 15,721 |

---

## 四、本地快速启动

### 1. 启动 PostgreSQL (`pgvector`) 与 Redis
```powershell
docker compose up -d
```

### 2. 配置大模型 API Key（本地 `.env`，不入 Git）
```powershell
Copy-Item backend\.env.example backend\.env
```
在 `backend/.env` 中填入你的 `LLM_BASE_URL` 和 `LLM_API_KEY`。

### 3. 启动 Python 后端（`uv` + FastAPI + LangGraph）
```powershell
cd backend
uv sync --python 3.12
uv run uvicorn app.main:app --host 0.0.0.0 --port 8080
```
运行单元测试：`uv run pytest -v`

### 4. 启动前端（Vue 3 + TypeScript）
```powershell
cd frontend
pnpm install
pnpm dev
```
访问 `http://localhost:5173`；运行 30 条离线评测：`python eval/run_eval.py --ingest-samples`（或 `.\eval\run_eval.ps1 -IngestSamples`）。
