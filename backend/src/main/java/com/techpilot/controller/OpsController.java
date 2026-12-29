package com.techpilot.controller;

import com.techpilot.trace.AgentTrace;
import com.techpilot.trace.AgentTraceRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ops")
public class OpsController {

    private final JdbcTemplate jdbcTemplate;
    private final AgentTraceRepository traceRepository;

    public OpsController(JdbcTemplate jdbcTemplate, AgentTraceRepository traceRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.traceRepository = traceRepository;
    }

    @GetMapping("/metrics")
    public List<Map<String, Object>> listMetrics() {
        return jdbcTemplate.queryForList(
                "SELECT id, service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team, updated_at FROM service_incident_metric ORDER BY error_rate_pct DESC"
        );
    }

    @GetMapping("/tickets")
    public List<Map<String, Object>> listTickets() {
        return jdbcTemplate.queryForList(
                "SELECT id, ticket_no, title, service_name, severity, description, assignee, status, created_at FROM ops_ticket ORDER BY created_at DESC LIMIT 50"
        );
    }

    @GetMapping("/traces")
    public List<AgentTrace> listTraces(@RequestParam(defaultValue = "30") int limit) {
        return traceRepository.listRecent(Math.min(Math.max(limit, 1), 100));
    }

    @GetMapping("/traces/summary")
    public Map<String, Object> traceSummary() {
        return traceRepository.summaryStats();
    }
}
