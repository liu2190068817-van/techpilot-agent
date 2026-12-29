package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * 工具 2：微服务运行指标与实时告警查询工具（结构化数据库查询）。
 */
@Component
public class ServiceMetricsQueryTool implements AgentTool {

    private final JdbcTemplate jdbcTemplate;

    public ServiceMetricsQueryTool(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public String name() {
        return "query_service_metrics";
    }

    @Override
    public String description() {
        return "查询生产环境微服务的实时运行指标（错误率、P99 延迟、QPS、健康状态、最近告警与负责团队）。当用户询问某个服务是否异常、错误率/延迟多少、最近有什么告警时调用。";
    }

    @Override
    public String parametersSchemaJson() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "serviceName": {
                      "type": "string",
                      "description": "微服务名称，例如 order-service、payment-service、inventory-service；留空或填 all 表示查询全部服务"
                    }
                  },
                  "additionalProperties": false
                }
                """;
    }

    @Override
    public ToolExecutionResult execute(JsonNode arguments, ToolContext context) {
        long start = System.currentTimeMillis();
        String serviceName = arguments.path("serviceName").asText("").trim();

        List<Map<String, Object>> rows;
        if (!StringUtils.hasText(serviceName) || "all".equalsIgnoreCase(serviceName)) {
            rows = jdbcTemplate.queryForList(
                    "SELECT service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team FROM service_incident_metric ORDER BY error_rate_pct DESC"
            );
        } else {
            rows = jdbcTemplate.queryForList(
                    "SELECT service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team FROM service_incident_metric WHERE LOWER(service_name) LIKE LOWER(?)",
                    "%" + serviceName + "%"
            );
        }

        long latency = System.currentTimeMillis() - start;
        if (rows.isEmpty()) {
            return ToolExecutionResult.ok(name(), "未找到服务 '" + serviceName + "' 的运行指标记录。", latency);
        }

        StringBuilder sb = new StringBuilder("微服务实时监控指标如下：\n");
        for (Map<String, Object> r : rows) {
            sb.append(String.format(
                    "- 服务：%s (%s) | 状态：%s | 错误率：%.2f%% | P99延迟：%sms | QPS：%s | 负责团队：%s | 最近告警：%s\n",
                    r.get("service_name"), r.get("env"), r.get("status"),
                    ((Number) r.get("error_rate_pct")).doubleValue(),
                    r.get("p99_latency_ms"), r.get("qps"), r.get("owner_team"), r.get("recent_alert")
            ));
        }
        return ToolExecutionResult.ok(name(), sb.toString(), latency);
    }
}
