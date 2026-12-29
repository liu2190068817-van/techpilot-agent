from concurrent.futures import ThreadPoolExecutor, TimeoutError as FuturesTimeoutError
from dataclasses import dataclass, field
from datetime import datetime
import json
import random
import time
from typing import Any, Callable, Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.config import settings
from app.db import get_conn
from app.rag import RetrievedChunk, rag_service


@dataclass
class ToolContext:
    session_id: str
    department: str = "all"


@dataclass
class ToolExecutionResult:
    tool_name: str
    success: bool
    output: str
    latency_ms: int
    fallback_used: bool = False
    rag_refused: bool = False
    citations: list[RetrievedChunk] = field(default_factory=list)


# ---------- Pydantic v2 强类型工具入参护栏 ----------

class KnowledgeSearchArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query: str = Field(..., min_length=1, max_length=300, description="用于检索知识库的精炼查询词，可保留精确错误码或配置项名")


class ServiceMetricsArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    serviceName: str = Field(default="all", description="微服务名称，例如 order-service；留空或填 all 表示查询全部服务")


class CreateOpsTicketArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    title: str = Field(..., min_length=4, max_length=120, description="工单标题，简明扼要")
    serviceName: str = Field(..., min_length=2, max_length=80, description="涉及的微服务名称，例如 order-service")
    severity: Literal["P0", "P1", "P2", "P3"] = Field(..., description="故障级别：P0 最高，P3 最低")
    description: str = Field(..., min_length=5, max_length=1000, description="故障现象、已查到的监控指标及初步排查建议")
    assignee: str = Field(default="oncall-sre", description="指派人或值班组，默认为 oncall-sre")


# ---------- 3 个确定性业务工具实现 ----------

def _exec_search_knowledge_base(args: KnowledgeSearchArgs, ctx: ToolContext) -> ToolExecutionResult:
    t0 = time.perf_counter()
    res = rag_service.hybrid_search(args.query, ctx.department)
    latency = int((time.perf_counter() - t0) * 1000)

    if res.refused:
        msg = (
            f"[RAG_REFUSED] {res.refusal_reason}。"
            "请明确告知用户：当前企业知识库中未检索到与该问题相关的可靠依据（或无权访问该部门文档），不要凭空编造。"
        )
        return ToolExecutionResult(
            tool_name="search_knowledge_base",
            success=True,
            output=msg,
            latency_ms=latency,
            rag_refused=True,
            citations=[],
        )

    lines = [f"检索到 {len(res.chunks)} 条高相关文档切片（回答时请用 [1][2] 标注引用来源）："]
    for i, c in enumerate(res.chunks, start=1):
        lines.append(
            f"[{i}] 文档《{c.document_title}》｜章节：{c.section_title}｜部门：{c.department}"
            f"｜向量分：{c.vector_score:.3f}｜关键词分：{c.fts_score:.3f}｜RRF：{c.rrf_score:.4f}\n{c.content}\n"
        )
    return ToolExecutionResult(
        tool_name="search_knowledge_base",
        success=True,
        output="\n".join(lines),
        latency_ms=latency,
        rag_refused=False,
        citations=res.chunks,
    )


def _exec_query_service_metrics(args: ServiceMetricsArgs, ctx: ToolContext) -> ToolExecutionResult:
    t0 = time.perf_counter()
    svc = (args.serviceName or "").strip()
    with get_conn() as conn:
        with conn.cursor() as cur:
            if not svc or svc.lower() == "all":
                cur.execute(
                    "SELECT service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team "
                    "FROM service_incident_metric ORDER BY error_rate_pct DESC"
                )
            else:
                cur.execute(
                    "SELECT service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team "
                    "FROM service_incident_metric WHERE LOWER(service_name) LIKE LOWER(%s)",
                    (f"%{svc}%",),
                )
            rows = cur.fetchall()
    latency = int((time.perf_counter() - t0) * 1000)

    if not rows:
        return ToolExecutionResult("query_service_metrics", True, f"未找到服务 '{svc}' 的运行指标记录。", latency)

    lines = ["微服务实时监控指标如下："]
    for r in rows:
        lines.append(
            f"- 服务：{r['service_name']} ({r['env']}) | 状态：{r['status']} | 错误率：{float(r['error_rate_pct']):.2f}% "
            f"| P99延迟：{r['p99_latency_ms']}ms | QPS：{r['qps']} | 负责团队：{r['owner_team']} | 最近告警：{r['recent_alert']}"
        )
    return ToolExecutionResult("query_service_metrics", True, "\n".join(lines), latency)


def _exec_create_ops_ticket(args: CreateOpsTicketArgs, ctx: ToolContext) -> ToolExecutionResult:
    t0 = time.perf_counter()
    assignee = args.assignee.strip() or "oncall-sre"
    ticket_no = f"TP-{datetime.now().strftime('%Y%m%d%H%M')}-{random.randint(100, 999)}"
    with get_conn() as conn:
        with conn.cursor() as cur:
            cur.execute(
                """
                INSERT INTO ops_ticket (ticket_no, title, service_name, severity, description, assignee, status)
                VALUES (%s, %s, %s, %s, %s, %s, 'OPEN')
                """,
                (ticket_no, args.title, args.serviceName, args.severity, args.description, assignee),
            )
    latency = int((time.perf_counter() - t0) * 1000)
    out = (
        f"工单创建成功！工单编号：{ticket_no} | 标题：{args.title} | 服务：{args.serviceName} "
        f"| 级别：{args.severity} | 指派：{assignee} | 状态：OPEN"
    )
    return ToolExecutionResult("create_ops_ticket", True, out, latency)


# ---------- 工具注册中心与安全护栏执行器 ----------

@dataclass
class RegisteredTool:
    name: str
    description: str
    args_model: type[BaseModel]
    handler: Callable[[Any, ToolContext], ToolExecutionResult]


class ToolRegistryAndExecutor:
    """
    工具注册中心与安全护栏：
    1. Pydantic v2 严格 Schema 校验（extra='forbid'，拦截幻觉参数、越界枚举、缺参）；
    2. 独立线程池 + 单工具超时熔断（默认 8s）；
    3. 异常降级兜底，防止单工具故障拖垮整个 Agent 链路。
    """

    def __init__(self, timeout_seconds: int | None = None) -> None:
        self._timeout = timeout_seconds or settings.agent_tool_timeout_seconds
        self._executor = ThreadPoolExecutor(max_workers=12, thread_name_prefix="tp-tool-")
        self._tools: dict[str, RegisteredTool] = {}

    def register(self, tool: RegisteredTool) -> None:
        self._tools[tool.name] = tool

    def get_openai_tool_definitions(self) -> list[dict[str, Any]]:
        defs: list[dict[str, Any]] = []
        for t in self._tools.values():
            schema = t.args_model.model_json_schema()
            schema.pop("title", None)
            defs.append(
                {
                    "type": "function",
                    "function": {
                        "name": t.name,
                        "description": t.description,
                        "parameters": schema,
                    },
                }
            )
        return defs

    def execute_safely(self, tool_name: str, raw_args_json: str, ctx: ToolContext) -> ToolExecutionResult:
        t0 = time.perf_counter()
        reg = self._tools.get(tool_name)
        if reg is None:
            return ToolExecutionResult(
                tool_name=tool_name,
                success=False,
                output=f"[GUARDRAIL_BLOCKED] 工具 '{tool_name}' 未注册，请仅使用已声明的工具。",
                latency_ms=int((time.perf_counter() - t0) * 1000),
                fallback_used=True,
            )

        # 护栏 1：JSON 解析 + Pydantic v2 强校验
        try:
            parsed_dict = json.loads(raw_args_json or "{}")
            if not isinstance(parsed_dict, dict):
                raise ValueError("参数必须是 JSON 对象")
            validated = reg.args_model.model_validate(parsed_dict)
        except (json.JSONDecodeError, ValidationError, ValueError) as exc:
            return ToolExecutionResult(
                tool_name=tool_name,
                success=False,
                output=f"[GUARDRAIL_VALIDATION_FAILED] 工具参数校验未通过：{exc}。请修正参数后重试或直接回复用户。",
                latency_ms=int((time.perf_counter() - t0) * 1000),
                fallback_used=True,
            )

        # 护栏 2：独立线程池 + 超时熔断 + 异常降级
        fut = self._executor.submit(reg.handler, validated, ctx)
        try:
            return fut.result(timeout=self._timeout)
        except FuturesTimeoutError:
            return ToolExecutionResult(
                tool_name=tool_name,
                success=False,
                output=f"[GUARDRAIL_TIMEOUT] 工具 {tool_name} 执行超过 {self._timeout} 秒已触发超时降级，请基于已有信息回复并提示用户稍后重试。",
                latency_ms=int((time.perf_counter() - t0) * 1000),
                fallback_used=True,
            )
        except Exception as exc:
            return ToolExecutionResult(
                tool_name=tool_name,
                success=False,
                output=f"[GUARDRAIL_FALLBACK] 工具 {tool_name} 执行异常并已降级：{exc}",
                latency_ms=int((time.perf_counter() - t0) * 1000),
                fallback_used=True,
            )


def build_default_tool_registry() -> ToolRegistryAndExecutor:
    registry = ToolRegistryAndExecutor()
    registry.register(
        RegisteredTool(
            name="search_knowledge_base",
            description="检索企业研发与运维知识库（规范文档、故障排查 SOP、错误码手册、发布回滚流程、安全规范）。当用户询问技术规范、错误码含义、排查步骤或公司内部流程时必须优先调用此工具。",
            args_model=KnowledgeSearchArgs,
            handler=_exec_search_knowledge_base,
        )
    )
    registry.register(
        RegisteredTool(
            name="query_service_metrics",
            description="查询生产环境微服务的实时运行指标（错误率、P99 延迟、QPS、健康状态、最近告警与负责团队）。当用户询问某个服务是否异常、错误率/延迟多少、最近有什么告警时调用。",
            args_model=ServiceMetricsArgs,
            handler=_exec_query_service_metrics,
        )
    )
    registry.register(
        RegisteredTool(
            name="create_ops_ticket",
            description="在工单系统中创建一张真实的运维故障排查或研发待办工单。仅当用户明确要求创建工单/报障/建待办，或在排查确认严重异常需要跟进时调用。",
            args_model=CreateOpsTicketArgs,
            handler=_exec_create_ops_ticket,
        )
    )
    return registry


tool_registry = build_default_tool_registry()
