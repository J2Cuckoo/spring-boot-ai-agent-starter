package com.agent;

import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.model.ThinkingParam;
import com.agent.workflow.AgentGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 思考模式开关（端到端，本地平台）：provider / 模型的默认值随每一次模型交互发出，
 * 单次调用可以覆盖；不指定时请求里没有任何开关参数。
 */
@Timeout(60)
class AgentThinkingTest {

    private static final String ANSWER = "好的。";

    private static LocalPlatform platform() throws InterruptedException {
        return LocalPlatform.start((streaming, body) ->
                streaming ? LocalPlatform.Reply.sse(ANSWER) : LocalPlatform.Reply.chat(ANSWER));
    }

    private static Provider.Builder provider(LocalPlatform platform) {
        return Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl(platform.baseUrl())
                .apiKey("k");
    }

    @Test
    void modelDefaultGoesOutOnEveryCallAndACallCanOverrideIt() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            try (Agent agent = Agent.builder()
                    .registerProvider(provider(platform).thinking(false).build())
                    .defaultModel("local:gpt-x")
                    .build()) {
                // 默认关闭：普通对话与流程节点（流式）的每一次交互都带开关
                assertThat(agent.chat("一").write()).isEqualTo(ANSWER);
                AgentGraph graph = new AgentGraph(agent).start("question").node("answer").end("answer");
                String result = graph.execute().input("question", "二").output();
                assertThat(result).isEqualTo(ANSWER);

                List<String> requests = platform.requests();
                assertThat(requests).hasSize(2);
                assertThat(requests.get(0)).contains("\"enable_thinking\":false");
                assertThat(requests.get(1)).contains("\"stream\":true").contains("\"enable_thinking\":false");
                // 单次调用覆盖：这一次开启
                assertThat(agent.chat("三").thinking(true).write()).isEqualTo(ANSWER);
                assertThat(platform.requests().get(2)).contains("\"enable_thinking\":true");
                // 后续调用回到默认
                assertThat(agent.chat("四").write()).isEqualTo(ANSWER);
                assertThat(platform.requests().get(3)).contains("\"enable_thinking\":false");
            }
        }
    }

    @Test
    void nothingIsSentWhenNothingIsConfigured() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            try (Agent agent = Agent.builder()
                    .registerProvider(provider(platform).build())
                    .defaultModel("local:gpt-x")
                    .build()) {
                assertThat(agent.chat("一").write()).isEqualTo(ANSWER);
                // 没有任何指定：请求体里没有开关参数，由平台决定
                assertThat(platform.requests().get(0)).doesNotContain("enable_thinking").doesNotContain("thinking");
            }
        }
    }

    @Test
    void parameterFormOfThePlatformIsUsed() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            // vLLM / SGLang：开关在 chat_template_kwargs 里
            try (Agent agent = Agent.builder()
                    .registerProvider(provider(platform).thinking(true)
                            .thinkingParam(ThinkingParam.CHAT_TEMPLATE_KWARGS).build())
                    .defaultModel("local:gpt-x")
                    .build()) {
                assertThat(agent.chat("一").write()).isEqualTo(ANSWER);
                assertThat(platform.requests().get(0))
                        .containsOnlyOnce("enable_thinking")
                        .contains("\"chat_template_kwargs\":{\"enable_thinking\":true}");
            }
        }
    }
}
