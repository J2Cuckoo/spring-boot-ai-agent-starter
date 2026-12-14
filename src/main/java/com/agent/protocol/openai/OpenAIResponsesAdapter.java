package com.agent.protocol.openai;

import com.agent.contract.AgentException;
import com.agent.contract.ChatEvent;
import com.agent.contract.ChatRequest;
import com.agent.contract.ErrorCodes;
import com.agent.contract.Message;
import com.agent.contract.ToolSpec;
import com.agent.model.ModelConfig;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.protocol.ProtocolAdapter;
import com.agent.serialize.JacksonConfig;
import com.agent.transport.FrameMode;
import com.agent.transport.HttpErrors;
import com.agent.transport.HttpRequestSpec;
import com.agent.transport.HttpResponse;
import com.agent.transport.SseFrame;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

/**
 * OpenAI Responses API 适配（POST /responses）。
 * 请求：model、instructions（system 合并）、input（消息列表）、temperature、max_output_tokens、stream。
 * 流式事件：response.output_text.delta 增量、response.completed 汇总（含 usage）。
 */
public final class OpenAIResponsesAdapter implements ProtocolAdapter {

    @Override
    public ProviderType type() {
        return ProviderType.OPENAI_RESPONSES;
    }

    @Override
    public FrameMode frameMode() {
        return FrameMode.SSE;
    }

    @Override
    public HttpRequestSpec buildRequest(Provider provider, ModelConfig model, ChatRequest request, boolean stream) {
        ObjectNode body = JacksonConfig.mapper().createObjectNode();
        body.put("model", model.modelName());

        // system 消息合并为 instructions；其余进 input
        StringBuilder instructions = new StringBuilder();
        ArrayNode input = body.putArray("input");
        for (Message m : request.messages()) {
            if (m.role() == Message.Role.SYSTEM) {
                if (!instructions.isEmpty()) {
                    instructions.append('\n');
                }
                instructions.append(m.content() == null ? "" : m.content());
                continue;
            }
            if (m.role() == Message.Role.ASSISTANT && !m.toolCalls().isEmpty()) {
                if (m.content() != null && !m.content().isEmpty()) {
                    input.addObject().put("role", "assistant").put("content", m.content());
                }
                for (com.agent.contract.ToolCall tc : m.toolCalls()) {
                    ObjectNode fc = input.addObject();
                    fc.put("type", "function_call");
                    fc.put("call_id", tc.id() == null ? "" : tc.id());
                    fc.put("name", tc.name() == null ? "" : tc.name());
                    fc.put("arguments", JacksonConfig.mapper().valueToTree(
                            tc.arguments() == null ? java.util.Map.of() : tc.arguments()).toString());
                }
                continue;
            }
            if (m.role() == Message.Role.TOOL) {
                ObjectNode out = input.addObject();
                out.put("type", "function_call_output");
                out.put("call_id", m.toolCallId() == null ? "" : m.toolCallId());
                out.put("output", m.content() == null ? "" : m.content());
                continue;
            }
            ObjectNode item = input.addObject();
            item.put("role", m.role() == Message.Role.ASSISTANT ? "assistant" : "user");
            item.put("content", m.content() == null ? "" : m.content());
        }
        if (!instructions.isEmpty()) {
            body.put("instructions", instructions.toString());
        }

        Double temperature = request.temperature() != null ? request.temperature() : model.temperature();
        if (temperature != null) {
            body.put("temperature", temperature);
        }
        Integer maxTokens = request.maxTokens() != null ? request.maxTokens() : model.maxTokens();
        if (maxTokens != null) {
            body.put("max_output_tokens", maxTokens);
        }
        if (stream) {
            body.put("stream", true);
        }
        if (!request.tools().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSpec spec : request.tools()) {
                ObjectNode t = tools.addObject();
                t.put("type", "function");
                t.put("name", spec.name());
                t.put("description", spec.description());
                t.set("parameters", JacksonConfig.mapper().valueToTree(spec.parameters()));
            }
        }
        if ("json".equals(request.responseFormat())) {
            body.putObject("text").putObject("format").put("type", "json_object");
        }
        model.extra().forEach((k, v) -> body.set(k, JacksonConfig.mapper().valueToTree(v)));
        request.extra().forEach((k, v) -> body.set(k, JacksonConfig.mapper().valueToTree(v)));
        // 思考模式开关：单次调用优先，其次模型、provider 的默认值；都没有时不带开关
        Boolean thinking = request.thinking() != null ? request.thinking() : model.thinking();
        if (thinking != null) {
            ObjectNode reasoning = body.get("reasoning") instanceof ObjectNode node ? node : body.putObject("reasoning");
            reasoning.put("effort", thinking ? "medium" : "none");
        }

        HttpRequestSpec.Builder spec = HttpRequestSpec.builder()
                .uri(OpenAIAdapter.join(provider.baseUrl(), "/responses"))
                .body(body.toString());
        if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
            spec.header("Authorization", "Bearer " + provider.apiKey());
        }
        return spec.build();
    }

    @Override
    public Flux<ChatEvent> parse(Flux<SseFrame> frames) {
        return frames
                .transform(df -> Flux.defer(() -> {
                    OpenAIResponsesEventParser parser = new OpenAIResponsesEventParser();
                    return df.concatMapIterable(parser::parse)
                            .concatWith(Flux.defer(() -> Flux.fromIterable(parser.done())));
                }))
                .doOnDiscard(SseFrame.class, SseFrame::release);
    }

    @Override
    public Flux<ChatEvent> parseResponse(HttpResponse response) {
        if (!response.ok()) {
            return Flux.error(HttpErrors.of(response.status(), response.bodyText()));
        }
        try {
            JsonNode root = JacksonConfig.mapper().readTree(response.body());
            List<ChatEvent> events = new ArrayList<>(3);
            StringBuilder text = new StringBuilder();
            List<ChatEvent.ToolCallCompleteEvent> toolEvents = new ArrayList<>();
            int toolIndex = 0;
            for (JsonNode item : root.path("output")) {
                if ("function_call".equals(item.path("type").asText())) {
                    String name = JacksonConfig.text(item.path("name"), "");
                    if (!name.isBlank()) {
                        String callId = JacksonConfig.text(item.path("call_id"), JacksonConfig.text(item.path("id"), ""));
                        toolEvents.add(new ChatEvent.ToolCallCompleteEvent(
                                toolIndex++, callId, name,
                                com.agent.tool.ToolCallParser.parse(item.path("arguments"))));
                    }
                    continue;
                }
                for (JsonNode part : item.path("content")) {
                    if ("output_text".equals(part.path("type").asText())) {
                        text.append(part.path("text").asText());
                    }
                }
            }
            if (!text.isEmpty()) {
                events.add(ChatEvent.token(text.toString()));
            }
            events.addAll(toolEvents);
            JsonNode usage = root.path("usage");
            if (usage.has("total_tokens")) {
                events.add(new ChatEvent.UsageEvent(
                        usage.path("input_tokens").asInt(0),
                        usage.path("output_tokens").asInt(0),
                        usage.path("total_tokens").asInt(0)));
            }
            events.add(new ChatEvent.DoneEvent("stop"));
            return Flux.fromIterable(events);
        } catch (Exception e) {
            return Flux.error(new AgentException(ErrorCodes.MODEL_ERROR,
                    "Responses 响应解析失败: " + e.getMessage(), false, e));
        }
    }
}
