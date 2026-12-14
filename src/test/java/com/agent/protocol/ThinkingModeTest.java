package com.agent.protocol;

import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.model.ModelConfig;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.model.ThinkingParam;
import com.agent.protocol.claude.ClaudeAdapter;
import com.agent.protocol.gemini.GeminiAdapter;
import com.agent.protocol.ollama.OllamaAdapter;
import com.agent.protocol.openai.OpenAIAdapter;
import com.agent.protocol.openai.OpenAIResponsesAdapter;
import com.agent.serialize.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 思考模式开关在各协议请求体中的形态：单次调用优先，其次模型、provider 的默认值；都没有时不带开关。
 */
class ThinkingModeTest {

    private static final Provider CHAT = Provider.builder("chat", ProviderType.OPENAI_CHAT_COMPLETIONS)
            .baseUrl("https://api.openai.com/v1").apiKey("k").build();

    private static JsonNode body(ProtocolAdapter adapter, Provider provider, ModelConfig model,
                                 ChatRequest request) {
        try {
            return JacksonConfig.mapper().readTree(adapter.buildRequest(provider, model, request, false).body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ChatRequest ask(Boolean thinking) {
        ChatRequest.Builder b = ChatRequest.builder().addMessage(Message.user("你好"));
        if (thinking != null) {
            b.thinking(thinking);
        }
        return b.build();
    }

    private static ModelConfig model(Provider provider, Boolean thinking) {
        return ModelConfig.builder("m", provider.name(), "model-x").thinking(thinking).build();
    }

    @Test
    void ollamaUsesTheThinkParameter() {
        OllamaAdapter adapter = new OllamaAdapter();
        Provider ollama = Provider.ollama("http://localhost:11434");
        ModelConfig model = model(ollama, null);

        assertThat(body(adapter, ollama, model, ask(false)).path("think").asBoolean()).isFalse();
        assertThat(body(adapter, ollama, model, ask(true)).path("think").asBoolean()).isTrue();
        // 都没有指定：不带开关，由平台决定
        assertThat(body(adapter, ollama, model, ask(null)).has("think")).isFalse();
        // 模型级默认
        assertThat(body(adapter, ollama, model(ollama, false), ask(null)).path("think").asBoolean()).isFalse();
    }

    @Test
    void chatCompletionsUsesTheParameterFormOfThePlatform() {
        OpenAIAdapter adapter = new OpenAIAdapter();
        ModelConfig model = model(CHAT, null);

        // 缺省形态：enable_thinking（通义千问、硅基流动等）
        assertThat(body(adapter, CHAT, model, ask(false)).path("enable_thinking").asBoolean()).isFalse();
        assertThat(body(adapter, CHAT, model, ask(true)).path("enable_thinking").asBoolean()).isTrue();
        // vLLM / SGLang
        Provider vllm = Provider.builder("vllm", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("http://localhost:8000/v1").thinkingParam(ThinkingParam.CHAT_TEMPLATE_KWARGS).build();
        assertThat(body(adapter, vllm, model(vllm, null), ask(false))
                .path("chat_template_kwargs").path("enable_thinking").asBoolean()).isFalse();
        // 智谱、火山方舟等
        Provider zhipu = Provider.builder("zhipu", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("https://open.bigmodel.cn/api/paas/v4")
                .thinkingParam(ThinkingParam.THINKING).thinking(true).build();
        assertThat(body(adapter, zhipu, model(zhipu, null), ask(true))
                .path("thinking").path("type").asText()).isEqualTo("enabled");
        assertThat(body(adapter, zhipu, model(zhipu, null), ask(false))
                .path("thinking").path("type").asText()).isEqualTo("disabled");
        // OpenAI
        Provider openai = Provider.builder("openai", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("https://api.openai.com/v1").thinkingParam(ThinkingParam.REASONING_EFFORT).build();
        assertThat(body(adapter, openai, model(openai, null), ask(false)).path("reasoning_effort").asText())
                .isEqualTo("none");
        assertThat(body(adapter, openai, model(openai, null), ask(true)).path("reasoning_effort").asText())
                .isEqualTo("medium");
        // 没有任何指定：请求体里没有任何开关参数
        JsonNode plain = body(adapter, CHAT, model, ask(null));
        assertThat(plain.has("enable_thinking")).isFalse();
        assertThat(plain.has("thinking")).isFalse();
        assertThat(plain.has("reasoning_effort")).isFalse();
        assertThat(plain.has("chat_template_kwargs")).isFalse();
    }

    @Test
    void perCallSwitchOverridesModelDefault() {
        OpenAIAdapter adapter = new OpenAIAdapter();
        ModelConfig off = model(CHAT, false);

        assertThat(body(adapter, CHAT, off, ask(null)).path("enable_thinking").asBoolean()).isFalse();
        assertThat(body(adapter, CHAT, off, ask(true)).path("enable_thinking").asBoolean()).isTrue();
        // 显式关闭后仍可再开启：请求对象互不影响
        assertThat(ChatRequest.builder().thinking(true).build().thinking()).isTrue();
        assertThat(ChatRequest.builder().thinking(true).build().toBuilder().build().thinking()).isTrue();
    }

    @Test
    void responsesUsesReasoningEffort() {
        OpenAIResponsesAdapter adapter = new OpenAIResponsesAdapter();
        Provider responses = Provider.builder("openai", ProviderType.OPENAI_RESPONSES)
                .baseUrl("https://api.openai.com/v1").apiKey("k").build();
        ModelConfig model = model(responses, null);

        assertThat(body(adapter, responses, model, ask(false)).path("reasoning").path("effort").asText())
                .isEqualTo("none");
        assertThat(body(adapter, responses, model, ask(true)).path("reasoning").path("effort").asText())
                .isEqualTo("medium");
        assertThat(body(adapter, responses, model, ask(null)).has("reasoning")).isFalse();
    }

    @Test
    void geminiUsesThinkingBudget() {
        GeminiAdapter adapter = new GeminiAdapter();
        Provider gemini = Provider.builder("gemini", ProviderType.GEMINI)
                .baseUrl("https://generativelanguage.googleapis.com/v1beta").apiKey("k").build();
        ModelConfig model = model(gemini, null);

        assertThat(body(adapter, gemini, model, ask(false))
                .path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt()).isZero();
        assertThat(body(adapter, gemini, model, ask(true))
                .path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt()).isEqualTo(-1);
        assertThat(body(adapter, gemini, model, ask(null))
                .path("generationConfig").has("thinkingConfig")).isFalse();
    }

    @Test
    void claudeUsesTheThinkingType() {
        ClaudeAdapter adapter = new ClaudeAdapter();
        Provider claude = Provider.builder("anthropic", ProviderType.ANTHROPIC_MESSAGES)
                .baseUrl("https://api.anthropic.com/v1").apiKey("k").build();
        ModelConfig model = ModelConfig.builder("m", "anthropic", "model-x").temperature(0.3).build();

        // 开启：adaptive；平台在思考开启时不接受采样参数，temperature 不再发送
        JsonNode on = body(adapter, claude, model, ask(true));
        assertThat(on.path("thinking").path("type").asText()).isEqualTo("adaptive");
        assertThat(on.has("temperature")).isFalse();
        // 关闭：disabled，temperature 照常
        JsonNode off = body(adapter, claude, model, ask(false));
        assertThat(off.path("thinking").path("type").asText()).isEqualTo("disabled");
        assertThat(off.path("temperature").asDouble()).isEqualTo(0.3);
        // 没有指定：不带开关
        assertThat(body(adapter, claude, model, ask(null)).has("thinking")).isFalse();
    }
}
