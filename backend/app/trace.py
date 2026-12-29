from typing import Any

from app.db import get_conn


class AgentTraceRepository:
    def save(
        self,
        session_id: str,
        user_query: str,
        mode: str,
        department: str,
        ttft_ms: int,
        total_latency_ms: int,
        step_count: int,
        tools_used: list[str],
        refused: bool,
        estimated_tokens: int,
    ) -> None:
        try:
            with get_conn() as conn:
                with conn.cursor() as cur:
                    cur.execute(
                        """
                        INSERT INTO agent_trace_log
                        (session_id, user_query, mode, department, ttft_ms, total_latency_ms, step_count, tools_used, refused, estimated_tokens)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                        """,
                        (
                            session_id,
                            user_query,
                            mode,
                            department,
                            ttft_ms,
                            total_latency_ms,
                            step_count,
                            ",".join(tools_used),
                            refused,
                            estimated_tokens,
                        ),
                    )
        except Exception:
            pass

    def list_recent(self, limit: int = 30) -> list[dict[str, Any]]:
        safe_limit = min(max(limit, 1), 100)
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(
                    """
                    SELECT id, session_id, user_query, mode, department, ttft_ms, total_latency_ms,
                           step_count, tools_used, refused, estimated_tokens, created_at
                    FROM agent_trace_log
                    ORDER BY created_at DESC
                    LIMIT %s
                    """,
                    (safe_limit,),
                )
                rows = cur.fetchall()
        return [
            {
                "id": r["id"],
                "sessionId": r["session_id"],
                "userQuery": r["user_query"],
                "mode": r["mode"],
                "department": r["department"],
                "ttftMs": r["ttft_ms"],
                "totalLatencyMs": r["total_latency_ms"],
                "stepCount": r["step_count"],
                "toolsUsed": r["tools_used"] or "",
                "refused": bool(r["refused"]),
                "estimatedTokens": r["estimated_tokens"],
                "createdAt": r["created_at"].isoformat() if r.get("created_at") else None,
            }
            for r in rows
        ]

    def summary_stats(self) -> dict[str, Any]:
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(
                    """
                    SELECT
                        COUNT(*) AS total_queries,
                        COALESCE(ROUND(AVG(ttft_ms)), 0) AS avg_ttft_ms,
                        COALESCE(ROUND(AVG(total_latency_ms)), 0) AS avg_latency_ms,
                        COALESCE(SUM(CASE WHEN refused THEN 1 ELSE 0 END), 0) AS refused_count,
                        COALESCE(SUM(step_count), 0) AS total_steps,
                        COALESCE(SUM(estimated_tokens), 0) AS total_tokens
                    FROM agent_trace_log
                    """
                )
                row = cur.fetchone()
        return {k: int(v or 0) for k, v in row.items()}


trace_repo = AgentTraceRepository()
