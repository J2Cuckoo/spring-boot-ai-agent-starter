package com.agent.tool;

import com.agent.serialize.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/**
 * 工具参数解析：统一兼容各平台 JSON 字符串或 JSON Object 两种形态 → Map。解析失败返回空 Map（不抛异常、不返回 null）。
 */
public final class ToolCallParser {

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank() || "null".equals(json.trim())) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JacksonConfig.mapper().readValue(json, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** 直接解析 JsonNode：兼容标准 JSON 字符串（OpenAI/Responses）与原生 JSON Object（Claude/Gemini/Ollama/部分兼容平台）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (node.isTextual()) {
            return parse(node.asText());
        }
        if (node.isObject()) {
            try {
                Map<String, Object> parsed = JacksonConfig.mapper().convertValue(node, Map.class);
                return parsed == null ? Map.of() : parsed;
            } catch (Exception e) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private ToolCallParser() {
    }
}
