# TechPilot 简历素材与实测数据交接简报（RESUME_BRIEF · Python FastAPI + LangGraph 版）

> 本文件供简历打磨对话直接读取，所有架构细节与评测数据均来自 `D:\Java后端项目\techpilot-agent` 真实代码与实测运行结果（2026-12-29）。

---

## 一、项目基本信息
- **项目名称**：TechPilot 企业级研发知识库与工具编排 AI Agent 平台
- **角色定位**：独立全栈开发（Python AI Agent 后端 + Vue 3 前端工作台）
- **开发时间**：2026.12
- **技术栈**：Python 3.12、FastAPI、LangGraph、Pydantic v2、OpenAI SDK、PostgreSQL (`pgvector`)、Redis 7、Vue 3、TypeScript、SSE、Docker
- **项目定位**：面向研发与运维团队的企业级技术知识库与排障 Agent 平台，与已有项目 FunMeet（Java 高并发微服务）形成“高并发 Java 后端 + Python AI Agent 工程落地”双栈核心项目组合。

---

## 二、5 大核心工程亮点（均为已落地真实代码）

1. **企业级混合检索 RAG + 部门权限隔离 + 双门控拒答防幻觉**
   - 支持 Markdown / PDF（`pypdf`）/ TXT 解析，实现 **Markdown 标题感知 + 段落递归切分（500 字窗口 + 80 字 Overlap）**。
   - 基于单库 `pgvector` 实现 **1024 维 HNSW 向量余弦检索 + 中英文混合分词全文检索（`tsvector` GIN，保留 `ERR_REDIS_LOCK_TIMEOUT` 等精确错误码）双路召回 + RRF 倒数排名融合（`k=60`）**。
   - 落地 **SQL 层部门级 Pre-filtering 权限隔离**（`all / backend / sre / security`），杜绝跨部门越权召回；基于实测余弦分分布校准**双门控拒答策略**（向量阈值 `0.58` + 强关键词精确命中例外 `fts >= 1.0`），正常回答附带 `[1][2]` 原文切片溯源。
2. **LangGraph 状态机 ReAct 多步工具编排与 3 重安全护栏**
   - 基于 **LangGraph `StateGraph`** 显式编排 `plan_node ⇄ tool_node → force_finalize_node` 状态流转，注册 3 类确定性业务工具：`search_knowledge_base`（混合检索）、`query_service_metrics`（生产微服务指标查询）、`create_ops_ticket`（运维工单写库），支持多跳自主串联。
   - 落地 3 重护栏：**Pydantic v2 严格入参校验（`extra="forbid"`）** 拦截幻觉枚举与非法字段、**最大步数条件边护栏（`max_steps=5`）** 防死循环烧 Token、**独立 `ThreadPoolExecutor` + 8s 单工具超时熔断与降级兜底**（`pytest` 单元测试全部通过）。
3. **Redis 多轮会话记忆与 Token 预算治理**
   - 基于 Redis `List` + `String` 实现 **滑动窗口（保留最近 6 条原文）+ 超窗历史自动摘要压缩（达到 10 条触发）+ 24h TTL**，控制长对话上下文窗口与 Token 成本。
4. **FastAPI SSE 全链路流式输出、慢 IO 隔离与全链路可观测性**
   - 通过 `StreamingResponse` + `asyncio.Queue` 实时推送思考轨迹、工具入参/耗时、引用角标与流式正文；阻塞推理通过 `asyncio.to_thread` 隔离，保护主事件循环。
   - 持久化记录 `agent_trace_log`（TTFT、总耗时、步数、工具清单、拒答标记、估算 Token），并在 Vue 3 + TS 企业暗色工作台可视化呈现。
5. **30 条离线评测闭环（真实实测数据）**
   - 测试集：12 条精确规范/错误码 RAG 问答 + 8 条多跳运维联动场景 + 10 条诱导幻觉与跨部门越权拒答边界。

---

## 三、真实离线评测对比数据（可直接写入简历）

| 评测模式 | Recall@4 切片命中率 | 关键事实回答准确率 | 幻觉/越权拒答率 | 平均 TTFT (ms) | 平均总耗时 (ms) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `direct`（纯大模型直出） | - | 66.7% | 0.0% | 276 | 15,538 |
| `vector_rag`（单路向量检索） | 83.3% | 83.3% | 0.0% | 501 | 6,643 |
| **`hybrid_rag`（混合+RRF+权限过滤+拒答阈值）** | **83.3%** | **83.3%** | **90.0%** | **349** | **1,719** |
| **`hybrid_agent`（LangGraph ReAct 多跳，8 题）** | - | **75.0%** | - | 15,721 | 15,721 |

### 可直接引用的量化亮点总结
- 关键事实回答准确率相比纯大模型直出由 **66.7% 提升至 83.3%**（+16.6%）；
- 幻觉与跨部门越权拒答率由 **0.0% 提升至 90.0%**，被拦截请求在检索层 **135ms–325ms 毫秒级返回**，零 Chat Token 浪费；
- `hybrid_rag` 相比 `vector_rag`，平均 TTFT 降低 **30.3%**（501ms → 349ms），平均总耗时降低 **74.1%**（6,643ms → 1,719ms）；
- `hybrid_agent` 在 8 条多跳运维联动题中取得 **75.0%** 综合成功率，自动完成“查告警 → 查 SOP → 建 P1 运维工单落库”闭环。
