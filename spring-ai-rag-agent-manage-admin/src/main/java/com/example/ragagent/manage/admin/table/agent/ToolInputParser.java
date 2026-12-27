package com.example.ragagent.manage.admin.table.agent;

import java.util.LinkedHashMap;
import java.util.Map;

import tools.jackson.databind.ObjectMapper;

/**
 * Stage1 tool_call 入参解析：JSON string → Map（非法 JSON 变空 map，交给 Dispatcher 报
 * INVALID_ARGUMENT）。ToolContext 由 ToolAgentService 直接用服务端注入字段构造。
 */
final class ToolInputParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolInputParser() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parse(String toolInput) {
        if (toolInput == null || toolInput.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = MAPPER.readValue(toolInput, Map.class);
            return parsed instanceof Map<?, ?> map
                    ? new LinkedHashMap<>((Map<String, Object>) map) : Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }
}