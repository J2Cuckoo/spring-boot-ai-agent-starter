package com.agent.protocol.ollama;

import com.agent.contract.ChatEvent;
import com.agent.contract.ErrorCodes;
import com.agent.serialize.JacksonConfig;
import com.agent.serialize.ZeroCopyJsonParser;
import com.agent.transport.SseFrame;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Ollama NDJSON 事件解析：每帧一个 JSON 对象，done=true 为最后一帧。
 */
public final class OllamaChatEventParser {

    private boolean doneEmitted;
    private int toolIndex;

    public List<ChatEvent> parse(SseFrame frame) {
        try {
            JsonNode root = ZeroCopyJsonParser.readTree(frame.data());
            List<ChatEvent> events = new ArrayList<>(3);
            if (root.has("error")) {
                events.add(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                        root.get("error").asText(), false));
                return events;
            }
            JsonNode message = root.path("message");
            String content = JacksonConfig.text(message.path("content"), "");
            if (!content.isEmpty()) {
                events.add(ChatEvent.token(content));
            } else if (!JacksonConfig.text(message.path("thinking"), "").isEmpty()) {
                events.add(ChatEvent.heartbeat());
            }
            for (JsonNode tc : message.path("tool_calls")) {
                JsonNode fn = tc.path("function");
                String name = JacksonConfig.text(fn.path("name"), "");
                if (!name.isBlank()) {
                    String id = JacksonConfig.text(tc.path("id"), name);
                    events.add(new ChatEvent.ToolCallCompleteEvent(
                            toolIndex++, id.isBlank() ? name : id, name,
                            com.agent.tool.ToolCallParser.parse(fn.path("arguments"))));
                }
            }
            if (root.path("done").asBoolean(false)) {
                int prompt = root.path("prompt_eval_count").asInt(0);
                int eval = root.path("eval_count").asInt(0);
                events.add(new ChatEvent.UsageEvent(prompt, eval, prompt + eval));
                events.add(new ChatEvent.DoneEvent(JacksonConfig.text(root.path("done_reason"), "stop")));
                doneEmitted = true;
            }
            return events;
        } catch (IOException e) {
            return List.of(new ChatEvent.ErrorEvent(ErrorCodes.MODEL_ERROR,
                    "Ollama 帧解析失败: " + e.getMessage(), false));
        } finally {
            frame.release();
        }
    }

    public List<ChatEvent> done() {
        if (doneEmitted) {
            return List.of();
        }
        doneEmitted = true;
        return List.of(new ChatEvent.DoneEvent("stop"));
    }
}
