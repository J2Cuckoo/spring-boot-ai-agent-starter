package com.agent.protocol.openai;

import com.agent.contract.ChatEvent;
import com.agent.contract.ErrorCodes;
import com.agent.serialize.ZeroCopyJsonParser;
import com.agent.transport.SseFrame;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Responses API SSE 事件解析：response.output_text.delta 增量文本、
 * function_call 全生命周期（output_item.added / function_call_arguments.delta|done / output_item.done）、
 * 推理增量保活、response.completed 汇总（含 usage）、response.failed / error 为错误。
 */
public final class OpenAIResponsesEventParser {

    /** 单个工具参数累积字符上限（4MB），防止异常无限流撑爆堆内存。 */
    private static final int MAX_TOOL_ARGS_CHARS = 4 * 1024 * 1024;

    private final Map<Integer, ToolAccumulator> tools = new LinkedHashMap<>();
    private final Map<String, Integer> itemIdToIndex = new LinkedHashMap<>();
    private boolean doneEmitted;

    private static final class ToolAccumulator {
        final int index;
        String callId = "";
        String name = "";
        final StringBuilder args = new StringBuilder();
        boolean emitted;

        ToolAccumulator(int index) {
            this.index = index;
        }
    }

    public List<ChatEvent> parse(SseFrame frame) {
        try {
            if (frame.isHeartbeat()) {
                return List.of(ChatEvent.heartbeat());
            }
            String event = frame.event() == null ? "" : frame.event();
            JsonNode data = ZeroCopyJsonParser.readTree(frame.data());
            if (event.isEmpty()) {
                event = data.path("type").asText("");
            }
            List<ChatEvent> events = new ArrayList<>(2);
            switch (event) {
                case "response.output_text.delta" -> {
                    String delta = data.path("delta").asText("");
                    if (!delta.isEmpty()) {
                        events.add(ChatEvent.token(delta));
                    }
                }
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    if (!data.path("delta").asText("").isEmpty()) {
                        events.add(ChatEvent.heartbeat());
                    }
                }
                case "response.output_item.added" -> {
                    JsonNode item = data.path("item");
                    if ("function_call".equals(item.path("type").asText())) {
                        int idx = data.path("output_index").asInt(tools.size());
                        ToolAccumulator acc = tools.computeIfAbsent(idx, ToolAccumulator::new);
                        String itemId = item.path("id").asText("");
                        if (!itemId.isEmpty()) {
                            itemIdToIndex.put(itemId, idx);
                        }
                        String callId = item.path("call_id").asText(itemId);
                        if (!callId.isEmpty()) {
                            acc.callId = callId;
                        }
                        String name = item.path("name").asText("");
                        if (!name.isEmpty()) {
                            acc.name = name;
                        }
                        String initialArgs = item.path("arguments").asText("");
                        if (!initialArgs.isEmpty() && acc.args.isEmpty()) {
                            acc.args.append(initialArgs);
                        }
                        events.add(ChatEvent.heartbeat());
                    }
                }
                case "response.function_call_arguments.delta" -> {
                    ToolAccumulator acc = resolveTool(data);
                    String delta = data.path("delta").asText("");
                    if (acc != null && !delta.isEmpty()) {
                        if (acc.args.length() + delta.length() > MAX_TOOL_ARGS_CHARS) {
                            return List.of(ChatEvent.error(ErrorCodes.MODEL_ERROR,
                                    "工具参数超过最大允许长度（" + MAX_TOOL_ARGS_CHARS + " chars）", false));
                        }
                        acc.args.append(delta);
                        events.add(new ChatEvent.ToolCallDeltaEvent(acc.index, acc.callId, acc.name, delta));
                    }
                }
                case "response.function_call_arguments.done" -> {
                    ToolAccumulator acc = resolveTool(data);
                    if (acc != null && !acc.emitted) {
                        String finalArgs = data.path("arguments").asText("");
                        if (!finalArgs.isEmpty()) {
                            acc.args.setLength(0);
                            acc.args.append(finalArgs);
                        }
                        emitToolIfValid(acc, events);
                    }
                }
                case "response.output_item.done" -> {
                    JsonNode item = data.path("item");
                    if ("function_call".equals(item.path("type").asText())) {
                        int idx = data.path("output_index").asInt(
                                itemIdToIndex.getOrDefault(item.path("id").asText(""), tools.size()));
                        ToolAccumulator acc = tools.computeIfAbsent(idx, ToolAccumulator::new);
                        if (!acc.emitted) {
                            String callId = item.path("call_id").asText(item.path("id").asText(""));
                            if (!callId.isEmpty()) {
                                acc.callId = callId;
                            }
                            String name = item.path("name").asText("");
                            if (!name.isEmpty()) {
                                acc.name = name;
                            }
                            JsonNode argsNode = item.get("arguments");
                            if (argsNode != null && !argsNode.isNull()) {
                                if (!acc.name.isBlank()) {
                                    acc.emitted = true;
                                    events.add(new ChatEvent.ToolCallCompleteEvent(
                                            acc.index, acc.callId, acc.name,
                                            com.agent.tool.ToolCallParser.parse(argsNode)));
                                }
                            } else {
                                emitToolIfValid(acc, events);
                            }
                        }
                    }
                }
                case "response.completed" -> {
                    flushPendingTools(events);
                    JsonNode usage = data.path("response").path("usage");
                    if (usage.has("total_tokens")) {
                        events.add(new ChatEvent.UsageEvent(
                                usage.path("input_tokens").asInt(0),
                                usage.path("output_tokens").asInt(0),
                                usage.path("total_tokens").asInt(0)));
                    }
                    events.add(new ChatEvent.DoneEvent("stop"));
                    doneEmitted = true;
                }
                case "response.failed" -> events.add(ChatEvent.error(ErrorCodes.MODEL_ERROR,
                        data.path("response").path("error").path("message").asText("响应失败"), false));
                case "error" -> events.add(ChatEvent.error(ErrorCodes.MODEL_ERROR,
                        data.path("message").asText("响应错误"), false));
                default -> {
                    // 其他生命周期事件忽略
                }
            }
            return events;
        } catch (IOException e) {
            return List.of(ChatEvent.error(ErrorCodes.MODEL_ERROR,
                    "Responses 事件解析失败: " + e.getMessage(), false));
        } finally {
            frame.release();
        }
    }

    public List<ChatEvent> done() {
        if (doneEmitted) {
            return List.of();
        }
        doneEmitted = true;
        List<ChatEvent> events = new ArrayList<>(tools.size() + 1);
        flushPendingTools(events);
        events.add(new ChatEvent.DoneEvent("stop"));
        return events;
    }

    private ToolAccumulator resolveTool(JsonNode data) {
        String itemId = data.path("item_id").asText("");
        if (!itemId.isEmpty() && itemIdToIndex.containsKey(itemId)) {
            return tools.get(itemIdToIndex.get(itemId));
        }
        if (data.has("output_index")) {
            return tools.get(data.path("output_index").asInt(0));
        }
        return null;
    }

    private void flushPendingTools(List<ChatEvent> events) {
        for (ToolAccumulator acc : tools.values()) {
            if (!acc.emitted) {
                emitToolIfValid(acc, events);
            }
        }
    }

    private static void emitToolIfValid(ToolAccumulator acc, List<ChatEvent> events) {
        acc.emitted = true;
        if (!acc.name.isBlank()) {
            events.add(new ChatEvent.ToolCallCompleteEvent(
                    acc.index, acc.callId, acc.name,
                    com.agent.tool.ToolCallParser.parse(acc.args.toString())));
        }
    }
}
