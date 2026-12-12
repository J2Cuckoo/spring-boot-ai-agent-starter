package com.agent;

import com.agent.contract.AgentException;
import com.agent.contract.ChatEvent;
import com.agent.contract.ChatStreamSubscriber;
import com.agent.contract.ErrorCodes;
import com.agent.model.ModelRef;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.output.AgentFile;
import com.agent.output.AgentFileRef;
import com.agent.serialize.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型免注册切换（端到端）：本地服务模拟 OpenAI 兼容平台。
 * 只配置 provider（平台与 key）即可引用任意模型；平台回报模型不存在时直接提示，不重试。
 */
@Timeout(30)
class AgentModelSwitchTest {

    private static final String NOT_FOUND =
            "{\"error\":{\"message\":\"Model Not Exist\",\"type\":\"invalid_request_error\"}}";

    /** 平台脚本：名字以 ghost 开头的模型回报不存在，其余按「来自 模型名 的回答」应答。 */
    private static LocalPlatform platform() throws InterruptedException {
        return LocalPlatform.start((streaming, body) -> {
            String model = model(body);
            if (model.startsWith("ghost")) {
                return LocalPlatform.Reply.notFound(NOT_FOUND);
            }
            String answer = "来自 " + model + " 的回答";
            return streaming ? LocalPlatform.Reply.sse(answer) : LocalPlatform.Reply.chat(answer);
        });
    }

    /** 只注册 provider，不注册任何模型：默认模型与切换模型都按真实名直接引用。 */
    private static Agent agent(LocalPlatform platform) {
        return Agent.builder()
                .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                        .baseUrl(platform.baseUrl())
                        .apiKey("k")
                        .maxTokens(256)
                        .build())
                .defaultModel("local:gpt-x")
                .build();
    }

    private static String model(String requestBody) throws IOException {
        return JacksonConfig.text(JacksonConfig.mapper().readTree(requestBody).path("model"), "");
    }

    /** 平台实际收到的请求模型名，按到达顺序。 */
    private static List<String> requestedModels(LocalPlatform platform) {
        return platform.requests().stream().map(body -> {
            try {
                return model(body);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }).toList();
    }

    @Test
    void unregisteredDefaultModelIsCalledDirectly() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            assertThat(agent.chat("hi").write()).isEqualTo("来自 gpt-x 的回答");
            assertThat(requestedModels(platform)).containsExactly("gpt-x");
            // 继承 provider 级默认参数；注册表不含任何模型
            assertThat(agent.resolveModel(agent.chat("hi")).maxTokens()).isEqualTo(256);
            assertThat(agent.config().registry().all()).isEmpty();
        }
    }

    @Test
    void usingSwitchesModelPerCall() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            assertThat(agent.chat("hi").using("local:qwen-y").write()).isEqualTo("来自 qwen-y 的回答");
            assertThat(agent.chat("hi").using(ModelRef.of("local", "llama-z")).write()).isEqualTo("来自 llama-z 的回答");
            assertThat(requestedModels(platform)).containsExactly("qwen-y", "llama-z");
        }
    }

    @Test
    void switchedModelStreamsTokens() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            List<String> tokens = new CopyOnWriteArrayList<>();
            agent.chat("hi").using("local:qwen-y").stream()
                    .subscribe(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            tokens.add(t.delta());
                        }
                    })
                    .write();

            assertThat(requestedModels(platform)).containsExactly("qwen-y");
            assertThat(tokens).containsExactly("来自 qwen-y 的回答");
        }
    }

    @Test
    void fileOutputWritesThePlainTextAnswer() throws Exception {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            Path dir = Files.createTempDirectory("agent-out");
            AgentFile file = agent.chat("hi").write(AgentFileRef.of(dir.toString(), "answer.txt"));

            // 只指定了写文件、没有指定 JSON：文件里就是模型返回的普通文本，不包任何 JSON 结构
            assertThat(Files.readString(Path.of(file.absolutePath()))).isEqualTo("来自 gpt-x 的回答");
            assertThat(file.sizeBytes())
                    .isEqualTo("来自 gpt-x 的回答".getBytes(StandardCharsets.UTF_8).length);
        }
    }

    @Test
    void missingModelOnPlatformIsReportedWithoutRetry() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            assertThatThrownBy(() -> agent.chat("hi").using("local:ghost").write())
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("模型不存在: local:ghost")
                    .hasMessageContaining("Model Not Exist")
                    .satisfies(e -> {
                        assertThat(((AgentException) e).code()).isEqualTo(ErrorCodes.MODEL_NOT_FOUND);
                        assertThat(((AgentException) e).retryable()).isFalse();
                    });
            assertThat(requestedModels(platform)).containsExactly("ghost");   // 不重试
        }
    }

    @Test
    void missingModelIsReportedOnStreamingPath() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            List<String> tokens = new CopyOnWriteArrayList<>();
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            assertThatThrownBy(() -> agent.chat("hi").using("local:ghost").stream()
                    .subscribe(new ChatStreamSubscriber() {
                        @Override
                        public void onToken(String delta) {
                            tokens.add(delta);
                        }

                        @Override
                        public void onError(Throwable error) {
                            errors.add(error);
                        }
                    })
                    .write())
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("模型不存在: local:ghost");
            assertThat(tokens).isEmpty();
            assertThat(errors).hasSize(1);
        }
    }

    @Test
    void unconfiguredProviderRejectedBeforeAnyRequest() throws InterruptedException {
        try (LocalPlatform platform = platform(); Agent agent = agent(platform)) {
            assertThatThrownBy(() -> agent.chat("hi").using("other:model").write())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未注册的 provider: other");
            assertThat(platform.requests()).isEmpty();
        }
    }
}
