package com.techpilot.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

@Repository
public class AgentTraceRepository {

    private static final Logger log = LoggerFactory.getLogger(AgentTraceRepository.class);
    private final JdbcTemplate jdbcTemplate;

    public AgentTraceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void save(
            String sessionId,
            String userQuery,
            String mode,
            String department,
            long ttftMs,
            long totalLatencyMs,
            int stepCount,
            List<String> toolsUsed,
            boolean refused,
            int estimatedTokens
    ) {
        try {
            String toolsStr = (toolsUsed == null || toolsUsed.isEmpty()) ? "" : String.join(",", toolsUsed);
            jdbcTemplate.update(
                    """
                    INSERT INTO agent_trace_log
                    (session_id, user_query, mode, department, ttft_ms, total_latency_ms, step_count, tools_used, refused, estimated_tokens)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    sessionId, userQuery, mode, department, ttftMs, totalLatencyMs, stepCount, toolsStr, refused, estimatedTokens
            );
        } catch (Exception e) {
            log.warn("Failed to persist agent trace: {}", e.getMessage());
        }
    }

    public List<AgentTrace> listRecent(int limit) {
        return jdbcTemplate.query(
                """
                SELECT id, session_id, user_query, mode, department, ttft_ms, total_latency_ms,
                       step_count, tools_used, refused, estimated_tokens, created_at
                FROM agent_trace_log
                ORDER BY created_at DESC
                LIMIT ?
                """,
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new AgentTrace(
                            rs.getLong("id"),
                            rs.getString("session_id"),
                            rs.getString("user_query"),
                            rs.getString("mode"),
                            rs.getString("department"),
                            rs.getLong("ttft_ms"),
                            rs.getLong("total_latency_ms"),
                            rs.getInt("step_count"),
                            rs.getString("tools_used"),
                            rs.getBoolean("refused"),
                            rs.getInt("estimated_tokens"),
                            ts != null ? ts.toLocalDateTime() : null
                    );
                },
                limit
        );
    }

    public Map<String, Object> summaryStats() {
        return jdbcTemplate.queryForMap(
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
        );
    }
}
