package com.techpilot.llm;

import com.fasterxml.jackson.databind.JsonNode;

public record ToolDefinition(
        String name,
        String description,
        JsonNode parametersSchema
) {}
