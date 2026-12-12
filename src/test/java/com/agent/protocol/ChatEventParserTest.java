package com.agent.protocol;

import com.agent.contract.ChatEvent;
import com.agent.protocol.claude.ClaudeEventParser;
import com.agent.protocol.ollama.OllamaChatEventParser;
import com.agent.protocol.openai.OpenAIChatEventParser;
import com.agent.transport.SseFrame;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatEventParserTest {

    private static SseFrame frame(String event, String data) {
        return new SseFrame(event, Unpooled.wrappedBuffer(data.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void openaiTokensUsageDoneAndToolAccumulation() {
        OpenAIChatEventParser parser = new OpenAIChatEventParser();
        List<ChatEvent> tokens = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}"));
        assertThat(tokens).hasSize(1);
        assertThat(((ChatEvent.TokenEvent) tokens.get(0)).delta()).isEqualTo("你好");

        // 工具增量累积
        parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"calc\",\"arguments\":\"{\\\"expr\\\":\"}}]}}]}"));
        List<ChatEvent> more = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"1+1\\\"}\"}}]}}]}"));
        assertThat(more).hasSize(1);
        assertThat(((ChatEvent.ToolCallDeltaEvent) more.get(0)).name()).isEqualTo("calc");

        List<ChatEvent> finish = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}],"
                        + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}"));
        assertThat(finish).hasSize(1);   // usage
        assertThat(((ChatEvent.UsageEvent) finish.get(0)).totalTokens()).isEqualTo(15);

        List<ChatEvent> done = parser.parse(frame(null, "[DONE]"));
        // ToolCallComplete + Done
        assertThat(done).hasSize(2);
        ChatEvent.ToolCallCompleteEvent complete = (ChatEvent.ToolCallCompleteEvent) done.get(0);
        assertThat(complete.arguments()).containsEntry("expr", "1+1");
        assertThat(((ChatEvent.DoneEvent) done.get(1)).finishReason()).isEqualTo("tool_calls");
    }

    @Test
    void openaiDoneFallbackWhenNoMarker() {
        OpenAIChatEventParser parser = new OpenAIChatEventParser();
        parser.parse(frame(null, "{\"choices\":[{\"delta\":{\"content\":\"x\"},\"finish_reason\":\"stop\"}]}"));
        List<ChatEvent> done = parser.done();
        assertThat(done).hasSize(1);
        assertThat(((ChatEvent.DoneEvent) done.get(0)).finishReason()).isEqualTo("stop");
    }

    @Test
    void claudeFullStreamLifecycle() {
        ClaudeEventParser parser = new ClaudeEventParser();
        assertThat(parser.parse(frame("ping", "{}"))).hasSize(1);   // HeartbeatEvent

        parser.parse(frame("message_start",
                "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":7}}}"));

        parser.parse(frame("content_block_start",
                "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"calc\"}}"));
        parser.parse(frame("content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\":1}\"}}"));
        List<ChatEvent> blockStop = parser.parse(frame("content_block_stop",
                "{\"type\":\"content_block_stop\",\"index\":1}"));
        assertThat(blockStop).hasSize(1);
        ChatEvent.ToolCallCompleteEvent tc = (ChatEvent.ToolCallCompleteEvent) blockStop.get(0);
        assertThat(tc.id()).isEqualTo("tu_1");
        assertThat(tc.arguments()).containsEntry("a", Integer.valueOf(1));

        parser.parse(frame("message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}"));
        List<ChatEvent> stop = parser.parse(frame("message_stop", "{\"type\":\"message_stop\"}"));
        assertThat(stop).hasSize(2);
        assertThat(((ChatEvent.UsageEvent) stop.get(0)).totalTokens()).isEqualTo(10);
        assertThat(((ChatEvent.DoneEvent) stop.get(1)).finishReason()).isEqualTo("end_turn");
    }

    @Test
    void ollamaNdjsonDoneFrame() {
        OllamaChatEventParser parser = new OllamaChatEventParser();
        List<ChatEvent> tokens = parser.parse(frame(null,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"done\":false}"));
        assertThat(tokens).hasSize(1);
        List<ChatEvent> last = parser.parse(frame(null,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"!\"},\"done\":true,"
                        + "\"prompt_eval_count\":4,\"eval_count\":6}"));
        assertThat(last).hasSize(3);
        assertThat(((ChatEvent.UsageEvent) last.get(1)).totalTokens()).isEqualTo(10);
        assertThat(((ChatEvent.DoneEvent) last.get(2)).finishReason()).isEqualTo("stop");
    }

    @Test
    void geminiStreamParsing() {
        com.agent.protocol.gemini.GeminiEventParser parser = new com.agent.protocol.gemini.GeminiEventParser();
        List<ChatEvent> events = parser.parse(frame(null,
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"答案\"}],\"role\":\"model\"}}],"
                        + "\"usageMetadata\":{\"promptTokenCount\":2,\"candidatesTokenCount\":3,\"totalTokenCount\":5}}"));
        assertThat(events).hasSize(2);
        assertThat(((ChatEvent.TokenEvent) events.get(0)).delta()).isEqualTo("答案");
        assertThat(((ChatEvent.UsageEvent) events.get(1)).totalTokens()).isEqualTo(5);

        List<ChatEvent> finish = parser.parse(frame(null,
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"。\"}]},\"finishReason\":\"STOP\"}]}"));
        assertThat(((ChatEvent.DoneEvent) finish.get(1)).finishReason()).isEqualTo("STOP");
    }

    // ---------------------------------------------------------------- Responses API

    @Test
    void openaiResponsesFullLifecycle() {
        com.agent.protocol.openai.OpenAIResponsesEventParser parser =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();

        // response.created / in_progress 等生命周期事件忽略
        assertThat(parser.parse(frame("response.created", "{\"type\":\"response.created\"}"))).isEmpty();
        assertThat(parser.parse(frame("response.in_progress", "{\"type\":\"response.in_progress\"}"))).isEmpty();

        // 增量文本
        List<ChatEvent> delta = parser.parse(frame("response.output_text.delta",
                "{\"type\":\"response.output_text.delta\",\"delta\":\"你好\"}"));
        assertThat(delta).hasSize(1);
        assertThat(((ChatEvent.TokenEvent) delta.get(0)).delta()).isEqualTo("你好");

        // completed：usage + done 一次给齐，done() 不再补发
        List<ChatEvent> completed = parser.parse(frame("response.completed",
                "{\"type\":\"response.completed\",\"response\":{\"usage\":"
                        + "{\"input_tokens\":7,\"output_tokens\":8,\"total_tokens\":15}}}"));
        assertThat(completed).hasSize(2);
        assertThat(((ChatEvent.UsageEvent) completed.get(0)).totalTokens()).isEqualTo(15);
        assertThat(((ChatEvent.DoneEvent) completed.get(1)).finishReason()).isEqualTo("stop");
        assertThat(parser.done()).isEmpty();
    }

    @Test
    void openaiResponsesDoneFallbackWithoutCompleted() {
        com.agent.protocol.openai.OpenAIResponsesEventParser parser =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();
        parser.parse(frame("response.output_text.delta", "{\"delta\":\"x\"}"));
        List<ChatEvent> done = parser.done();
        assertThat(done).hasSize(1);
        assertThat(((ChatEvent.DoneEvent) done.get(0)).finishReason()).isEqualTo("stop");
    }

    @Test
    void openaiResponsesFailedAndErrorEvents() {
        com.agent.protocol.openai.OpenAIResponsesEventParser parser =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();
        List<ChatEvent> failed = parser.parse(frame("response.failed",
                "{\"response\":{\"error\":{\"message\":\"上下文超限\"}}}"));
        assertThat(((ChatEvent.ErrorEvent) failed.get(0)).code()).isEqualTo("MODEL_ERROR");

        List<ChatEvent> error = parser.parse(frame("error", "{\"message\":\"限流\"}"));
        assertThat(((ChatEvent.ErrorEvent) error.get(0)).message()).isEqualTo("限流");
    }

    // ---------------------------------------------------------------- 坏帧容错

    @Test
    void malformedJsonFrameBecomesErrorEventNotThrow() {
        // 传输层按 SSE 帧切分，坏 JSON（截断/非 JSON）不应炸掉解析器，转为 ErrorEvent
        OpenAIChatEventParser chatParser = new OpenAIChatEventParser();
        List<ChatEvent> bad = chatParser.parse(frame(null, "{\"choices\":[{\"delta\":{\"con"));
        assertThat(bad).hasSize(1);
        assertThat(((ChatEvent.ErrorEvent) bad.get(0)).code()).isEqualTo("MODEL_ERROR");

        com.agent.protocol.openai.OpenAIResponsesEventParser responsesParser =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();
        List<ChatEvent> badResponses = responsesParser.parse(frame("response.output_text.delta", "{broken"));
        assertThat(badResponses).hasSize(1);
        assertThat(((ChatEvent.ErrorEvent) badResponses.get(0)).code()).isEqualTo("MODEL_ERROR");
    }

    @Test
    void openaiErrorFrameInStream() {
        OpenAIChatEventParser parser = new OpenAIChatEventParser();
        List<ChatEvent> events = parser.parse(frame(null,
                "{\"error\":{\"message\":\"配额不足\",\"type\":\"insufficient_quota\"}}"));
        assertThat(events).hasSize(1);
        assertThat(((ChatEvent.ErrorEvent) events.get(0)).message()).isEqualTo("配额不足");
    }

    // ---------------------------------------------------------------- 流式思考模型保活

    @Test
    void openaiReasoningContentEmitsHeartbeatWithoutPollutingTokens() {
        OpenAIChatEventParser parser = new OpenAIChatEventParser();

        // 推理增量（reasoning_content / reasoning）刷新首包与活跃状态
        List<ChatEvent> r1 = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"content\":null,\"reasoning_content\":\"先想一想\"}}]}"));
        assertThat(r1).hasSize(1);
        assertThat(r1.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);

        List<ChatEvent> r2 = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"reasoning\":\"继续推理\"}}]}"));
        assertThat(r2).hasSize(1);
        assertThat(r2.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);

        // 空值 / null 不发心跳
        assertThat(parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":null}}]}"))).isEmpty();
        assertThat(parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"reasoning_content\":\"\"}}]}"))).isEmpty();

        // 同帧已有正文时直接发 TokenEvent，不重复发心跳
        List<ChatEvent> mixed = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"content\":\"结论\",\"reasoning_content\":\"收尾\"}}]}"));
        assertThat(mixed).hasSize(1);
        assertThat(((ChatEvent.TokenEvent) mixed.get(0)).delta()).isEqualTo("结论");
    }

    @Test
    void claudeResponsesOllamaReasoningDeltasEmitHeartbeat() {
        ClaudeEventParser claude = new ClaudeEventParser();
        List<ChatEvent> c = claude.parse(frame("content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"分析中\"}}"));
        assertThat(c).hasSize(1);
        assertThat(c.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);

        com.agent.protocol.openai.OpenAIResponsesEventParser responses =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();
        List<ChatEvent> r = responses.parse(frame("response.reasoning_summary_text.delta",
                "{\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"步骤1\"}"));
        assertThat(r).hasSize(1);
        assertThat(r.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);

        OllamaChatEventParser ollama = new OllamaChatEventParser();
        List<ChatEvent> o = ollama.parse(frame(null,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"thinking\":\"思考中\"},\"done\":false}"));
        assertThat(o).hasSize(1);
        assertThat(o.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);
    }

    @Test
    void openaiToolCallDeltaEmptyNameOrIdDoesNotOverwriteFirstChunk() {
        // SiliconFlow / vLLM (如 Qwen3) 常见格式：后续 tool_calls 增量帧带 id="" 和 name=""
        OpenAIChatEventParser parser = new OpenAIChatEventParser();
        parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\","
                        + "\"function\":{\"name\":\"use_skill\",\"arguments\":\"{\\\"id\\\":\"}}]}}]}"));
        List<ChatEvent> second = parser.parse(frame(null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"\","
                        + "\"function\":{\"name\":\"\",\"arguments\":\"\\\"demo\\\"}\"}}]}}]}"));
        assertThat(second).hasSize(1);
        ChatEvent.ToolCallDeltaEvent delta = (ChatEvent.ToolCallDeltaEvent) second.get(0);
        assertThat(delta.id()).isEqualTo("call_abc");
        assertThat(delta.name()).isEqualTo("use_skill");

        List<ChatEvent> done = parser.parse(frame(null, "[DONE]"));
        assertThat(done).hasSize(2);
        ChatEvent.ToolCallCompleteEvent complete = (ChatEvent.ToolCallCompleteEvent) done.get(0);
        assertThat(complete.id()).isEqualTo("call_abc");
        assertThat(complete.name()).isEqualTo("use_skill");
        assertThat(complete.arguments()).containsEntry("id", "demo");
    }

    @Test
    void openaiResponsesStreamingFunctionCallLifecycle() {
        com.agent.protocol.openai.OpenAIResponsesEventParser parser =
                new com.agent.protocol.openai.OpenAIResponsesEventParser();
        List<ChatEvent> added = parser.parse(frame("response.output_item.added",
                "{\"output_index\":0,\"item\":{\"id\":\"fc_1\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_1\",\"name\":\"weather\",\"arguments\":\"\"}}"));
        assertThat(added).hasSize(1);
        assertThat(added.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);

        List<ChatEvent> delta = parser.parse(frame("response.function_call_arguments.delta",
                "{\"item_id\":\"fc_1\",\"output_index\":0,\"delta\":\"{\\\"city\\\":\\\"北京\\\"}\"}"));
        assertThat(delta).hasSize(1);
        assertThat(((ChatEvent.ToolCallDeltaEvent) delta.get(0)).name()).isEqualTo("weather");

        List<ChatEvent> argDone = parser.parse(frame("response.function_call_arguments.done",
                "{\"item_id\":\"fc_1\",\"output_index\":0,\"arguments\":\"{\\\"city\\\":\\\"北京\\\"}\"}"));
        assertThat(argDone).hasSize(1);
        ChatEvent.ToolCallCompleteEvent tc = (ChatEvent.ToolCallCompleteEvent) argDone.get(0);
        assertThat(tc.id()).isEqualTo("call_1");
        assertThat(tc.name()).isEqualTo("weather");
        assertThat(tc.arguments()).containsEntry("city", "北京");

        // 随后的 output_item.done 不重复发射
        assertThat(parser.parse(frame("response.output_item.done",
                "{\"output_index\":0,\"item\":{\"id\":\"fc_1\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_1\",\"name\":\"weather\",\"arguments\":\"{\\\"city\\\":\\\"北京\\\"}\"}}")))
                .isEmpty();
    }

    @Test
    void ollamaStreamingToolCallsParsed() {
        OllamaChatEventParser parser = new OllamaChatEventParser();
        List<ChatEvent> events = parser.parse(frame(null,
                "{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":["
                        + "{\"function\":{\"name\":\"search\",\"arguments\":{\"q\":\"java\"}}}]},\"done\":true}"));
        assertThat(events).anySatisfy(e -> {
            assertThat(e).isInstanceOf(ChatEvent.ToolCallCompleteEvent.class);
            ChatEvent.ToolCallCompleteEvent tc = (ChatEvent.ToolCallCompleteEvent) e;
            assertThat(tc.name()).isEqualTo("search");
            assertThat(tc.arguments()).containsEntry("q", "java");
        });
    }

    @Test
    void geminiThoughtPartEmitsHeartbeatWithoutPollutingText() {
        com.agent.protocol.gemini.GeminiEventParser parser = new com.agent.protocol.gemini.GeminiEventParser();
        List<ChatEvent> events = parser.parse(frame(null,
                "{\"candidates\":[{\"content\":{\"parts\":["
                        + "{\"thought\":true,\"text\":\"内部思考\"},"
                        + "{\"text\":\"最终回答\"}]}}]}"));
        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ChatEvent.HeartbeatEvent.class);
        assertThat(((ChatEvent.TokenEvent) events.get(1)).delta()).isEqualTo("最终回答");
    }

    @Test
    void claudeAndGeminiMergeConsecutiveToolResultsIntoSingleUserTurn() throws Exception {
        com.agent.contract.ChatRequest req = com.agent.contract.ChatRequest.builder()
                .addMessage(com.agent.contract.Message.system("s1"))
                .addMessage(com.agent.contract.Message.system("s2"))
                .addMessage(com.agent.contract.Message.user("hi"))
                .addMessage(com.agent.contract.Message.assistantWithTools("", List.of(
                        new com.agent.contract.ToolCall("c1", "t1", java.util.Map.of("a", Integer.valueOf(1))),
                        new com.agent.contract.ToolCall("c2", "t2", java.util.Map.of("b", Integer.valueOf(2))))))
                .addMessage(com.agent.contract.Message.tool("c1", "r1"))
                .addMessage(com.agent.contract.Message.tool("c2", "r2"))
                .build();

        com.agent.model.Provider claudeP = com.agent.model.Provider.builder(
                        "c", com.agent.model.ProviderType.ANTHROPIC_MESSAGES)
                .baseUrl("http://localhost").apiKey("k").build();
        com.fasterxml.jackson.databind.JsonNode claudeBody = com.agent.serialize.JacksonConfig.mapper()
                .readTree(new com.agent.protocol.claude.ClaudeAdapter()
                        .buildRequest(claudeP, com.agent.model.ModelConfig.of("m", "c", "claude"), req, false).body());
        // user -> assistant(2 tool_use) -> 单条 user(2 tool_result)
        assertThat(claudeBody.path("messages")).hasSize(3);
        assertThat(claudeBody.path("messages").get(2).path("role").asText()).isEqualTo("user");
        assertThat(claudeBody.path("messages").get(2).path("content")).hasSize(2);

        com.agent.model.Provider geminiP = com.agent.model.Provider.builder(
                        "g", com.agent.model.ProviderType.GEMINI)
                .baseUrl("http://localhost").apiKey("k").build();
        com.fasterxml.jackson.databind.JsonNode geminiBody = com.agent.serialize.JacksonConfig.mapper()
                .readTree(new com.agent.protocol.gemini.GeminiAdapter()
                        .buildRequest(geminiP, com.agent.model.ModelConfig.of("m", "g", "gemini"), req, false).body());
        assertThat(geminiBody.path("systemInstruction").path("parts").get(0).path("text").asText())
                .isEqualTo("s1\ns2");
        assertThat(geminiBody.path("contents")).hasSize(3);
        assertThat(geminiBody.path("contents").get(2).path("parts")).hasSize(2);
    }

    @Test
    void toolCallParserAndSchemaValidatorAreNullSafeAndFlexibleAcrossProviders() {
        assertThat(com.agent.tool.ToolCallParser.parse(" null ")).isEmpty();
        assertThat(com.agent.tool.ToolCallParser.parse((com.fasterxml.jackson.databind.JsonNode) null)).isEmpty();
        assertThat(com.agent.tool.ToolSchemaValidator.validate(null, null)).isEmpty();

        com.agent.contract.ToolSpec spec = new com.agent.contract.ToolSpec("add", "sum",
                java.util.Map.of("type", "object",
                        "properties", java.util.Map.of("n", java.util.Map.of("type", "integer")),
                        "required", List.of("n")));
        // 模型输出整数型浮点 2.0 也应通过 integer 校验
        assertThat(com.agent.tool.ToolSchemaValidator.validate(java.util.Map.of("n", Double.valueOf(2.0)), spec)).isEmpty();
        assertThat(com.agent.tool.ToolSchemaValidator.validate(java.util.Map.of("n", Double.valueOf(2.5)), spec)).hasSize(1);
    }
}
