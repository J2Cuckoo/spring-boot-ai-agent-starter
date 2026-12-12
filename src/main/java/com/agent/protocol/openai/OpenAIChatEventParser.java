package com.agent.protocol.openai;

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
 * OpenAI chat/completions SSE 事件解析（有状态，每次订阅新建实例）。
 * 累积 tool_calls 增量，在 [DONE] 或 finish_reason 时补发 ToolCallCompleteEvent。
 */
public final class OpenAIChatEventParser {

    /** 单个工具参数累积字符上限（4MB），防止异常无限流撑爆堆内存。 */
    private static final int MAX_TOOL_ARGS_CHARS = 4 * 1024 * 1024;

    private final Map<Integer, ToolAccumulator> tools = new LinkedHashMap<>();
    private String finishReason;
    private boolean doneEmitted;

    private static final class ToolAccumulator {
        String id = "";
        String name = "";
        final StringBuilder args = new StringBuilder();
    }

    public List<ChatEvent> parse(SseFrame frame) {
        try {
            if (frame.isHeartbeat()) {
                return List.of(ChatEvent.heartbeat());
            }
            String text = frame.dataAsText().trim();
            if ("[DONE]".equals(text)) {
                return done();
            }
            JsonNode root = ZeroCopyJsonParser.readTree(frame.data());
            List<ChatEvent> events = new ArrayList<>(3);
            JsonNode err = root.get("error");
            if (err != null && !err.isNull()) {
                events.add(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                        JacksonConfig.text(err.path("message"), "模型侧错误"), false));
                return events;
            }
            JsonNode usage = root.get("usage");
            if (usage != null && usage.isObject() && usage.has("total_tokens")) {
                events.add(new ChatEvent.UsageEvent(
                        usage.path("prompt_tokens").asInt(0),
                        usage.path("completion_tokens").asInt(0),
                        usage.path("total_tokens").asInt(0)));
            }
            JsonNode choices = root.get("choices");
            if (choices != null && choices.isArray() && !choices.isEmpty()) {
                JsonNode choice = choices.get(0);
                JsonNode delta = choice.get("delta");
                if (delta != null) {
                    String content = JacksonConfig.text(delta.path("content"), null);
                    if (content != null && !content.isEmpty()) {
                        events.add(ChatEvent.token(content));
                    }
                    JsonNode toolCalls = delta.get("tool_calls");
                    if (toolCalls != null && toolCalls.isArray()) {
                        for (JsonNode tc : toolCalls) {
                            int index = tc.path("index").asInt(0);
                            ToolAccumulator acc = tools.computeIfAbsent(Integer.valueOf(index), i -> new ToolAccumulator());
                            if (tc.hasNonNull("id")) {
                                String id = tc.get("id").asText();
                                // 部分 OpenAI 兼容平台（如 SiliconFlow/vLLM）后续增量帧会带空串 id，不得覆盖首帧 id
                                if (!id.isEmpty()) {
                                    acc.id = id;
                                }
                            }
                            JsonNode fn = tc.get("function");
                            if (fn != null) {
                                if (fn.hasNonNull("name")) {
                                    String name = fn.get("name").asText();
                                    // 忽略后续增量帧里的空串 name；兼容每帧重复完整名与分片拼接两种形态
                                    if (!name.isEmpty()) {
                                        if (acc.name.isEmpty()) {
                                            acc.name = name;
                                        } else if (!acc.name.equals(name)) {
                                            acc.name = acc.name + name;
                                        }
                                    }
                                }
                                String argsDelta = JacksonConfig.text(fn.path("arguments"), "");
                                if (!argsDelta.isEmpty()) {
                                    if (acc.args.length() + argsDelta.length() > MAX_TOOL_ARGS_CHARS) {
                                        return List.of(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                                                "工具参数超过最大允许长度（" + MAX_TOOL_ARGS_CHARS + " chars）", false));
                                    }
                                    acc.args.append(argsDelta);
                                    events.add(new ChatEvent.ToolCallDeltaEvent(
                                            index, acc.id, acc.name, argsDelta));
                                }
                            }
                        }
                    }
                    // 思考模型推理增量或 tool_calls 首帧（仅有 id/name 尚无 arguments）：
                    // 本帧无其他事件时发 HeartbeatEvent 刷新首包与空闲计时
                    if (events.isEmpty() && (hasNonEmptyText(delta, "reasoning_content", "reasoning")
                            || (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()))) {
                        events.add(ChatEvent.heartbeat());
                    }
                }
                String fr = JacksonConfig.text(choice.path("finish_reason"), null);
                if (fr != null) {
                    finishReason = fr;
                }
            }
            return events;
        } catch (IOException e) {
            return List.of(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                    "SSE 帧解析失败: " + e.getMessage(), false));
        } finally {
            frame.release();
        }
    }

    /** 流正常结束（[DONE]）时的事件收尾。 */
    public List<ChatEvent> done() {
        List<ChatEvent> events = new ArrayList<>(tools.size() + 1);
        if (!doneEmitted) {
            tools.forEach((index, acc) -> {
                if (acc.id.isEmpty() && acc.name.isEmpty() && acc.args.isEmpty()) {
                    return;   // 跳过空占位 tool_calls 帧
                }
                events.add(new ChatEvent.ToolCallCompleteEvent(
                        index, acc.id, acc.name, com.agent.tool.ToolCallParser.parse(acc.args.toString())));
            });
            events.add(new ChatEvent.DoneEvent(finishReason == null ? "stop" : finishReason));
            doneEmitted = true;
        }
        return events;
    }

    private static boolean hasNonEmptyText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode v = node.get(field);
            if (v != null && v.isTextual() && !v.asText().isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
