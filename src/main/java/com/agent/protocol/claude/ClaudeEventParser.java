package com.agent.protocol.claude;

import com.agent.contract.ChatEvent;
import com.agent.contract.ErrorCodes;
import com.agent.serialize.JacksonConfig;
import com.agent.serialize.ZeroCopyJsonParser;
import com.agent.transport.SseFrame;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude messages SSE 事件解析（按 event 类型分派，有状态，每次订阅新建实例）。
 */
public final class ClaudeEventParser {

    /** 单个工具参数累积字符上限（4MB），防止异常无限流撑爆堆内存。 */
    private static final int MAX_TOOL_ARGS_CHARS = 4 * 1024 * 1024;

    private final Map<Integer, ToolAccumulator> tools = new LinkedHashMap<>();
    private int inputTokens;
    private int outputTokens;
    private String stopReason;
    private boolean doneEmitted;

    private static final class ToolAccumulator {
        final String id;
        final String name;
        final StringBuilder args = new StringBuilder();

        ToolAccumulator(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public List<ChatEvent> parse(SseFrame frame) {
        try {
            if (frame.isHeartbeat()) {
                return List.of(ChatEvent.heartbeat());
            }
            String event = frame.event() == null ? "" : frame.event();
            if (event.isEmpty() || "ping".equals(event)) {
                return event.isEmpty() ? List.of() : List.of(ChatEvent.heartbeat());
            }
            JsonNode data = ZeroCopyJsonParser.readTree(frame.data());
            List<ChatEvent> events = new ArrayList<>(2);
            switch (event) {
                case "message_start" -> inputTokens = data.path("message").path("usage").path("input_tokens").asInt(0);
                case "content_block_start" -> {
                    JsonNode block = data.path("content_block");
                    int index = data.path("index").asInt(0);
                    if ("tool_use".equals(block.path("type").asText())) {
                        String name = JacksonConfig.text(block.path("name"), "");
                        if (!name.isBlank()) {
                            tools.put(Integer.valueOf(index), new ToolAccumulator(JacksonConfig.text(block.path("id"), ""), name));
                            events.add(ChatEvent.heartbeat());
                        }
                    }
                }
                case "content_block_delta" -> {
                    int index = data.path("index").asInt(0);
                    JsonNode delta = data.path("delta");
                    String type = JacksonConfig.text(delta.path("type"), "");
                    if ("text_delta".equals(type)) {
                        String text = JacksonConfig.text(delta.path("text"), "");
                        if (!text.isEmpty()) {
                            events.add(ChatEvent.token(text));
                        }
                    } else if ("input_json_delta".equals(type)) {
                        ToolAccumulator acc = tools.get(Integer.valueOf(index));
                        if (acc != null) {
                            String partial = JacksonConfig.text(delta.path("partial_json"), "");
                            if (acc.args.length() + partial.length() > MAX_TOOL_ARGS_CHARS) {
                                return List.of(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                                        "工具参数超过最大允许长度（" + MAX_TOOL_ARGS_CHARS + " chars）", false));
                            }
                            acc.args.append(partial);
                            events.add(new ChatEvent.ToolCallDeltaEvent(index, acc.id, acc.name, partial));
                        }
                    } else if ("thinking_delta".equals(type) && !JacksonConfig.text(delta.path("thinking"), "").isEmpty()) {
                        // 扩展思考增量刷新首包/活跃状态，避免长思考触发首包超时
                        events.add(ChatEvent.heartbeat());
                    }
                }
                case "content_block_stop" -> {
                    int index = data.path("index").asInt(0);
                    ToolAccumulator acc = tools.remove(Integer.valueOf(index));
                    if (acc != null) {
                        events.add(new ChatEvent.ToolCallCompleteEvent(index, acc.id, acc.name,
                                com.agent.tool.ToolCallParser.parse(acc.args.toString())));
                    }
                }
                case "message_delta" -> {
                    stopReason = JacksonConfig.text(data.path("delta").path("stop_reason"), stopReason);
                    outputTokens = data.path("usage").path("output_tokens").asInt(outputTokens);
                }
                case "message_stop" -> {
                    if (!doneEmitted) {
                        tools.forEach((index, acc) -> {
                            if (!acc.name.isBlank()) {
                                events.add(new ChatEvent.ToolCallCompleteEvent(index, acc.id, acc.name,
                                        com.agent.tool.ToolCallParser.parse(acc.args.toString())));
                            }
                        });
                        tools.clear();
                        events.add(new ChatEvent.UsageEvent(inputTokens, outputTokens, inputTokens + outputTokens));
                        events.add(new ChatEvent.DoneEvent(stopReason == null ? "stop" : stopReason));
                        doneEmitted = true;
                    }
                }
                case "error" -> events.add(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                        JacksonConfig.text(data.path("error").path("message"), "模型侧错误"), false));
                default -> {
                    // 未知事件忽略
                }
            }
            return events;
        } catch (IOException e) {
            return List.of(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                    "Claude SSE 帧解析失败: " + e.getMessage(), false));
        } finally {
            frame.release();
        }
    }

    /** 流结束兜底（无 message_stop 时）。 */
    public List<ChatEvent> done() {
        if (!doneEmitted) {
            doneEmitted = true;
            List<ChatEvent> events = new ArrayList<>(tools.size() + 2);
            tools.forEach((index, acc) -> {
                if (!acc.name.isBlank()) {
                    events.add(new ChatEvent.ToolCallCompleteEvent(
                            index, acc.id, acc.name, com.agent.tool.ToolCallParser.parse(acc.args.toString())));
                }
            });
            tools.clear();
            events.add(new ChatEvent.UsageEvent(inputTokens, outputTokens, inputTokens + outputTokens));
            events.add(new ChatEvent.DoneEvent(stopReason == null ? "stop" : stopReason));
            return events;
        }
        return List.of();
    }
}
