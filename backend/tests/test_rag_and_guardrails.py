import time

from pydantic import BaseModel, ConfigDict, Field

from app.rag import RetrievedChunk, build_ts_query, fuse_with_rrf, split_markdown_chunks, tokenize_for_index
from app.tools import CreateOpsTicketArgs, RegisteredTool, ToolContext, ToolExecutionResult, ToolRegistryAndExecutor


def test_heading_aware_chunker_and_tokenizer():
    md = (
        "# 分布式锁规范\n本规范适用于核心交易链路。\n\n"
        "## 1. 超时配置\n"
        + "Redisson 看门狗默认 30 秒续期说明。".repeat(1) if False else ""
    )
    md = (
        "# 分布式锁规范\n本规范适用于核心交易链路。\n\n"
        "## 1. 超时配置\n"
        + ("Redisson 看门狗默认 30 秒续期说明。" * 30)
        + "\n\n## 2. 错误码 ERR_REDIS_LOCK_TIMEOUT\n排查 Redis 慢查询与 JVM GC 停顿。"
    )
    chunks = split_markdown_chunks(md, chunk_size=200, chunk_overlap=40)
    assert len(chunks) >= 3
    assert any("ERR_REDIS_LOCK_TIMEOUT" in c.section_title for c in chunks)

    tokens = tokenize_for_index("排查 ERR_REDIS_LOCK_TIMEOUT 分布式锁超时问题")
    assert "err_redis_lock_timeout" in tokens
    assert "分布" in tokens
    assert "|" in build_ts_query("ERR_REDIS_LOCK_TIMEOUT 怎么处理")


def test_rrf_fusion_boosts_dual_recall():
    doc_a = RetrievedChunk(1, 10, "规范A", "all", "章节1", "内容A", vector_score=0.88)
    doc_b_vec = RetrievedChunk(2, 10, "规范B", "all", "章节2", "内容B", vector_score=0.80)
    doc_b_fts = RetrievedChunk(2, 10, "规范B", "all", "章节2", "内容B", fts_score=0.75)
    doc_c_fts = RetrievedChunk(3, 11, "规范C", "all", "章节3", "内容C", fts_score=0.60)

    fused = fuse_with_rrf([doc_a, doc_b_vec], [doc_b_fts, doc_c_fts], rrf_k=60, final_top_k=3)
    assert len(fused) == 3
    assert fused[0].chunk_id == 2
    assert fused[0].vector_score == 0.80
    assert fused[0].fts_score == 0.75
    assert fused[0].rrf_score > fused[1].rrf_score


def test_pydantic_schema_guardrail_and_timeout_fallback():
    registry = ToolRegistryAndExecutor(timeout_seconds=1)
    registry.register(
        RegisteredTool(
            name="create_ops_ticket",
            description="test",
            args_model=CreateOpsTicketArgs,
            handler=lambda args, ctx: ToolExecutionResult("create_ops_ticket", True, "created", 1),
        )
    )

    bad = registry.execute_safely(
        "create_ops_ticket",
        '{"title":"test title","serviceName":"order-service","severity":"P99","description":"bad enum"}',
        ToolContext("s1", "all"),
    )
    assert not bad.success
    assert bad.fallback_used
    assert "GUARDRAIL_VALIDATION_FAILED" in bad.output

    class EmptyArgs(BaseModel):
        model_config = ConfigDict(extra="forbid")
        x: str = Field(default="ok")

    def slow_handler(args, ctx):
        time.sleep(2.5)
        return ToolExecutionResult("slow_tool", True, "late", 2500)

    registry.register(RegisteredTool("slow_tool", "slow", EmptyArgs, slow_handler))
    timed_out = registry.execute_safely("slow_tool", "{}", ToolContext("s1", "all"))
    assert not timed_out.success
    assert timed_out.fallback_used
    assert "GUARDRAIL_TIMEOUT" in timed_out.output
