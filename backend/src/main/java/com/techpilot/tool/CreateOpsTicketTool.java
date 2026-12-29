package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 工具 3：运维故障/待办工单创建工具（写库动作型工具）。
 */
@Component
public class CreateOpsTicketTool implements AgentTool {

    private final JdbcTemplate jdbcTemplate;

    public CreateOpsTicketTool(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public String name() {
        return "create_ops_ticket";
    }

    @Override
    public String description() {
        return "在工单系统中创建一张真实的运维故障排查或研发待办工单。仅当用户明确要求创建工单/报障/建待办，或在排查确认严重异常需要跟进时调用。";
    }

    @Override
    public String parametersSchemaJson() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "title": {
                      "type": "string",
                      "minLength": 4,
                      "maxLength": 120,
                      "description": "工单标题，简明扼要"
                    },
                    "serviceName": {
                      "type": "string",
                      "minLength": 2,
                      "maxLength": 80,
                      "description": "涉及的微服务名称，例如 order-service"
                    },
                    "severity": {
                      "type": "string",
                      "enum": ["P0", "P1", "P2", "P3"],
                      "description": "故障级别：P0 最高，P3 最低"
                    },
                    "description": {
                      "type": "string",
                      "minLength": 5,
                      "maxLength": 1000,
                      "description": "故障现象、已查到的监控指标及初步排查建议"
                    },
                    "assignee": {
                      "type": "string",
                      "description": "指派人或值班组，默认为 oncall-sre"
                    }
                  },
                  "required": ["title", "serviceName", "severity", "description"],
                  "additionalProperties": false
                }
                """;
    }

    @Override
    public ToolExecutionResult execute(JsonNode arguments, ToolContext context) {
        long start = System.currentTimeMillis();
        String title = arguments.path("title").asText();
        String serviceName = arguments.path("serviceName").asText();
        String severity = arguments.path("severity").asText();
        String description = arguments.path("description").asText();
        String assignee = arguments.path("assignee").asText("oncall-sre");
        if (assignee.isBlank()) {
            assignee = "oncall-sre";
        }

        String ticketNo = "TP-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmm"))
                + "-" + ThreadLocalRandom.current().nextInt(100, 999);

        jdbcTemplate.update(
                "INSERT INTO ops_ticket (ticket_no, title, service_name, severity, description, assignee, status) VALUES (?, ?, ?, ?, ?, ?, 'OPEN')",
                ticketNo, title, serviceName, severity, description, assignee
        );

        long latency = System.currentTimeMillis() - start;
        String output = String.format(
                "工单创建成功！工单编号：%s | 标题：%s | 服务：%s | 级别：%s | 指派：%s | 状态：OPEN",
                ticketNo, title, serviceName, severity, assignee
        );
        return ToolExecutionResult.ok(name(), output, latency);
    }
}
