package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;

public interface AgentTool {

    String name();

    String description();

    String parametersSchemaJson();

    ToolExecutionResult execute(JsonNode arguments, ToolContext context);
}
