import time
from typing import Any, Callable, TypedDict

from langgraph.graph import END, START, StateGraph

from app.config import settings
from app.llm import ToolCallItem, llm_client
from app.memory import memory_service
from app.rag import RetrievedChunk, rag_service
from app.tools import ToolContext, tool_registry
from app.trace import trace_repo

SYSTEM_PROMPT = """你是 TechPilot，面向研发与运维团队的企业级技术知识库与工具编排 AI 助手。
请严格遵守以下工程规范：
1. 回答企业内部技术规范、错误码、排障 SOP、发布流程等问题时，必须优先调用 `search_knowledge_base` 工具检索，禁止凭记忆编造内部规范。
2. 回答微服务实时状态、错误率、P99 延迟、活动告警时，必须调用 `query_service_metrics` 工具查询实时数据。
3. 当用户要求创建故障工单/待办，或在排查出严重告警后需要跟进时，调用 `create_ops_ticket` 工具建单，并在最终回复中给出工单编号。
4. 如果知识库工具返回 `[RAG_REFUSED]`，说明知识库没有可靠依据或超出当前部门权限，请直接礼貌拒答，明确说明“当前知识库未收录该内容或无权访问”，严禁编造答案。
5. 引用知识库切片回答时，请在对应句子末尾标注引用编号，如 [1]、[2]。
6. 回复简洁、结构化（善用 Markdown 列表与代码块），体现资深 SRE/后端工程师的专业度。"""


def make_event(event_type: str, title: str | None = None, detail: str | None = None, data: Any = None) -> dict[str, Any]:
    return {
        "type": event_type,
        "title": title,
        "detail": detail,
        "data": data,
        "timestampMs": int(time.time() * 1000),
    }


class AgentState(TypedDict):
    session_id: str
    user_query: str
    department: str
    messages: list[dict[str, Any]]
    pending_tool_calls: list[ToolCallItem]
    step_count: int
    max_steps: int
    tools_used: list[str]
    citations: dict[int, RetrievedChunk]
    rag_refused: bool
    total_tokens: int
    final_answer: str
    ttft_ms: int
    start_ts: float
    steps: list[dict[str, Any]]


class LangGraphAgentOrchestrator:
    """
    基于 LangGraph StateGraph 的企业级 ReAct 多步工具编排引擎：
      START -> plan_node --(has_tool_calls & step < max_steps)--> tool_node -> plan_node
                         --(step >= max_steps & has_tool_calls)--> force_finalize_node -> END
                         --(no_tool_calls)--> END
    """

    def _build_graph(self, emit: Callable[[dict[str, Any]], None]):
        tool_defs = tool_registry.get_openai_tool_definitions()

        def plan_node(state: AgentState) -> dict[str, Any]:
            next_step = state["step_count"] + 1
            resp = llm_client.chat(state["messages"], tools=tool_defs, temperature=0.2)
            new_tokens = state["total_tokens"] + resp.total_tokens

            if not resp.has_tool_calls:
                ttft = state["ttft_ms"]
                if ttft < 0:
                    ttft = int((time.perf_counter() - state["start_ts"]) * 1000)
                if resp.content:
                    for i in range(0, len(resp.content), 8):
                        emit(make_event("token", None, resp.content[i : i + 8], None))
                return {
                    "step_count": next_step,
                    "total_tokens": new_tokens,
                    "pending_tool_calls": [],
                    "final_answer": resp.content,
                    "ttft_ms": ttft,
                }

            # 记录助手发出的 tool_calls 报文
            assistant_msg: dict[str, Any] = {
                "role": "assistant",
                "content": resp.content or "",
                "tool_calls": [
                    {
                        "id": tc.id,
                        "type": "function",
                        "function": {"name": tc.name, "arguments": tc.arguments_json},
                    }
                    for tc in resp.tool_calls
                ],
            }
            return {
                "step_count": next_step,
                "total_tokens": new_tokens,
                "messages": state["messages"] + [assistant_msg],
                "pending_tool_calls": resp.tool_calls,
            }

        def tool_node(state: AgentState) -> dict[str, Any]:
            ctx = ToolContext(session_id=state["session_id"], department=state["department"])
            new_msgs = list(state["messages"])
            tools_used = list(state["tools_used"])
            citations = dict(state["citations"])
            rag_refused = state["rag_refused"]

            for tc in state["pending_tool_calls"]:
                tools_used.append(tc.name)
                emit(
                    make_event(
                        "tool_call",
                        f"调用工具：{tc.name}",
                        tc.arguments_json,
                        {"tool": tc.name, "args": tc.arguments_json, "step": state["step_count"]},
                    )
                )
                exec_res = tool_registry.execute_safely(tc.name, tc.arguments_json, ctx)
                if exec_res.rag_refused:
                    rag_refused = True
                if exec_res.citations:
                    for c in exec_res.citations:
                        citations.setdefault(c.chunk_id, c)
                    emit(
                        make_event(
                            "citations",
                            f"命中 {len(citations)} 条知识库原文切片",
                            None,
                            [c.to_camel_dict() for c in citations.values()],
                        )
                    )
                emit(
                    make_event(
                        "tool_result",
                        f"工具 {tc.name} 完成（{exec_res.latency_ms}ms{'，已触发降级' if exec_res.fallback_used else ''}）",
                        exec_res.output[:280] + ("..." if len(exec_res.output) > 280 else ""),
                        {
                            "tool": tc.name,
                            "success": exec_res.success,
                            "fallbackUsed": exec_res.fallback_used,
                            "latencyMs": exec_res.latency_ms,
                        },
                    )
                )
                new_msgs.append(
                    {
                        "role": "tool",
                        "tool_call_id": tc.id,
                        "name": tc.name,
                        "content": exec_res.output,
                    }
                )

            return {
                "messages": new_msgs,
                "pending_tool_calls": [],
                "tools_used": tools_used,
                "citations": citations,
                "rag_refused": rag_refused,
            }

        def force_finalize_node(state: AgentState) -> dict[str, Any]:
            emit(
                make_event(
                    "thought",
                    f"触发最大步数护栏（{state['max_steps']} 步）",
                    "为防止死循环消耗 Token，已收敛工具调用并流式生成最终答复。",
                )
            )
            msgs = list(state["messages"]) + [
                {
                    "role": "system",
                    "content": "已达到最大工具调用步数上限，请立即基于目前收集到的信息给出清晰、诚实的最终答复，不要再调用工具。",
                }
            ]
            ttft_box = [state["ttft_ms"]]

            def on_tok(tok: str) -> None:
                if ttft_box[0] < 0:
                    ttft_box[0] = int((time.perf_counter() - state["start_ts"]) * 1000)
                emit(make_event("token", None, tok, None))

            resp = llm_client.stream_chat(msgs, temperature=0.2, on_token=on_tok)
            return {
                "final_answer": resp.content,
                "total_tokens": state["total_tokens"] + resp.total_tokens,
                "ttft_ms": ttft_box[0],
            }

        def route_after_plan(state: AgentState) -> str:
            if not state["pending_tool_calls"]:
                return END
            return "tool_node"

        def route_after_tool(state: AgentState) -> str:
            if state["step_count"] >= state["max_steps"]:
                return "force_finalize_node"
            return "plan_node"

        graph = StateGraph(AgentState)
        graph.add_node("plan_node", plan_node)
        graph.add_node("tool_node", tool_node)
        graph.add_node("force_finalize_node", force_finalize_node)
        graph.add_edge(START, "plan_node")
        graph.add_conditional_edges("plan_node", route_after_plan, {"tool_node": "tool_node", END: END})
        graph.add_conditional_edges(
            "tool_node",
            route_after_tool,
            {"plan_node": "plan_node", "force_finalize_node": "force_finalize_node"},
        )
        graph.add_edge("force_finalize_node", END)
        return graph.compile()

    def run_agent(
        self,
        session_id: str,
        user_query: str,
        department: str = "all",
        save_memory: bool = True,
        on_event: Callable[[dict[str, Any]], None] | None = None,
    ) -> dict[str, Any]:
        start_ts = time.perf_counter()
        safe_dept = (department or "all").strip().lower() or "all"
        recorded_steps: list[dict[str, Any]] = []

        def emit(evt: dict[str, Any]) -> None:
            if evt["type"] != "token":
                recorded_steps.append(evt)
            if on_event:
                on_event(evt)

        messages: list[dict[str, Any]] = [
            {"role": "system", "content": f"{SYSTEM_PROMPT}\n当前用户所属部门权限范围：{safe_dept}"}
        ]
        if save_memory and session_id:
            snap = memory_service.load_context(session_id)
            if snap.summary:
                messages.append({"role": "system", "content": f"【历史对话压缩摘要】\n{snap.summary}"})
            messages.extend(snap.recent_messages)
        messages.append({"role": "user", "content": user_query})

        emit(make_event("thought", "LangGraph 状态机启动", "正在分析意图并规划工具调用步骤..."))

        app = self._build_graph(emit)
        initial_state: AgentState = {
            "session_id": session_id,
            "user_query": user_query,
            "department": safe_dept,
            "messages": messages,
            "pending_tool_calls": [],
            "step_count": 0,
            "max_steps": settings.agent_max_steps,
            "tools_used": [],
            "citations": {},
            "rag_refused": False,
            "total_tokens": 0,
            "final_answer": "",
            "ttft_ms": -1,
            "start_ts": start_ts,
            "steps": recorded_steps,
        }

        final_state = app.invoke(initial_state)
        total_latency = int((time.perf_counter() - start_ts) * 1000)
        final_ttft = final_state["ttft_ms"] if final_state["ttft_ms"] >= 0 else total_latency
        final_citations = [c.to_camel_dict() for c in final_state["citations"].values()]

        if save_memory and session_id:
            memory_service.append_turn(session_id, user_query, final_state["final_answer"])

        trace_repo.save(
            session_id=session_id or "ephemeral",
            user_query=user_query,
            mode="hybrid_agent",
            department=safe_dept,
            ttft_ms=final_ttft,
            total_latency_ms=total_latency,
            step_count=final_state["step_count"],
            tools_used=final_state["tools_used"],
            refused=final_state["rag_refused"],
            estimated_tokens=final_state["total_tokens"],
        )

        emit(
            make_event(
                "done",
                "完成",
                None,
                {
                    "ttftMs": final_ttft,
                    "totalLatencyMs": total_latency,
                    "stepCount": final_state["step_count"],
                    "refused": final_state["rag_refused"],
                    "toolsUsed": final_state["tools_used"],
                    "estimatedTokens": final_state["total_tokens"],
                },
            )
        )

        return {
            "sessionId": session_id,
            "mode": "hybrid_agent",
            "answer": final_state["final_answer"],
            "refused": final_state["rag_refused"],
            "ttftMs": final_ttft,
            "totalLatencyMs": total_latency,
            "stepCount": final_state["step_count"],
            "toolsUsed": final_state["tools_used"],
            "estimatedTokens": final_state["total_tokens"],
            "citations": final_citations,
            "steps": recorded_steps,
        }

    def run_for_evaluation(self, mode: str, query: str, department: str = "all") -> dict[str, Any]:
        start_ts = time.perf_counter()
        safe_dept = (department or "all").strip().lower() or "all"
        m = mode.lower()

        if m == "hybrid_agent":
            return self.run_agent(f"eval-{int(time.time()*1000)}", query, safe_dept, save_memory=False)

        ttft_box = [-1]

        def on_tok(_: str) -> None:
            if ttft_box[0] < 0:
                ttft_box[0] = int((time.perf_counter() - start_ts) * 1000)

        if m == "direct":
            resp = llm_client.stream_chat(
                [
                    {"role": "system", "content": "你是企业技术助手，请直接回答用户问题。"},
                    {"role": "user", "content": query},
                ],
                temperature=0.2,
                on_token=on_tok,
            )
            total = int((time.perf_counter() - start_ts) * 1000)
            return {
                "sessionId": "eval",
                "mode": "direct",
                "answer": resp.content,
                "refused": False,
                "ttftMs": ttft_box[0] if ttft_box[0] >= 0 else total,
                "totalLatencyMs": total,
                "stepCount": 1,
                "toolsUsed": [],
                "estimatedTokens": resp.total_tokens,
                "citations": [],
                "steps": [],
            }

        if m == "vector_rag":
            hits = rag_service.vector_search_only(query, safe_dept, settings.rag_final_top_k)
            ctx_text = _format_chunks_context(hits)
            resp = llm_client.stream_chat(
                [
                    {"role": "system", "content": f"你是企业技术助手，请结合以下参考片段回答问题。\n\n{ctx_text}"},
                    {"role": "user", "content": query},
                ],
                temperature=0.2,
                on_token=on_tok,
            )
            total = int((time.perf_counter() - start_ts) * 1000)
            return {
                "sessionId": "eval",
                "mode": "vector_rag",
                "answer": resp.content,
                "refused": False,
                "ttftMs": ttft_box[0] if ttft_box[0] >= 0 else total,
                "totalLatencyMs": total,
                "stepCount": 1,
                "toolsUsed": ["vector_search"],
                "estimatedTokens": resp.total_tokens,
                "citations": [c.to_camel_dict() for c in hits],
                "steps": [],
            }

        # hybrid_rag：双路召回 + RRF + 部门 Pre-filtering + 双门控拒答阈值
        search = rag_service.hybrid_search(query, safe_dept)
        if search.refused:
            total = int((time.perf_counter() - start_ts) * 1000)
            refusal = f"抱歉，当前企业知识库中未检索到与该问题高相关的可靠依据（{search.refusal_reason}），为避免幻觉我无法给出确切答案。"
            return {
                "sessionId": "eval",
                "mode": "hybrid_rag",
                "answer": refusal,
                "refused": True,
                "ttftMs": total,
                "totalLatencyMs": total,
                "stepCount": 1,
                "toolsUsed": ["hybrid_search"],
                "estimatedTokens": 0,
                "citations": [],
                "steps": [],
            }

        ctx_text = _format_chunks_context(search.chunks)
        resp = llm_client.stream_chat(
            [
                {
                    "role": "system",
                    "content": f"你是严谨的企业技术助手。只能严格依据以下知识库切片回答，并在句末用 [1][2] 标注引用来源；若切片无法回答则明确拒答。\n\n{ctx_text}",
                },
                {"role": "user", "content": query},
            ],
            temperature=0.2,
            on_token=on_tok,
        )
        total = int((time.perf_counter() - start_ts) * 1000)
        return {
            "sessionId": "eval",
            "mode": "hybrid_rag",
            "answer": resp.content,
            "refused": False,
            "ttftMs": ttft_box[0] if ttft_box[0] >= 0 else total,
            "totalLatencyMs": total,
            "stepCount": 1,
            "toolsUsed": ["hybrid_search"],
            "estimatedTokens": resp.total_tokens,
            "citations": [c.to_camel_dict() for c in search.chunks],
            "steps": [],
        }


def _format_chunks_context(chunks: list[RetrievedChunk]) -> str:
    if not chunks:
        return "（无检索结果）"
    return "\n\n".join(
        f"[{i}] 《{c.document_title}》- {c.section_title}:\n{c.content}" for i, c in enumerate(chunks, start=1)
    )


orchestrator = LangGraphAgentOrchestrator()
