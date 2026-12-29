package com.techpilot.agent;

public record AgentStepEvent(
        String type,
        String title,
        String detail,
        Object data,
        long timestampMs
) {
    public static AgentStepEvent of(String type, String title, String detail, Object data) {
        return new AgentStepEvent(type, title, detail, data, System.currentTimeMillis());
    }
}
