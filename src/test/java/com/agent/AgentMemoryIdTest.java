package com.agent;

import com.agent.contract.AgentMemoryId;
import com.agent.contract.AgentTool;
import com.agent.contract.AgentToolParam;
import com.agent.memory.MemoryStore;
import com.agent.memory.MemoryTier;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.InterceptorContext;
import com.agent.pipeline.impl.MemoryInterceptor;
import com.agent.serialize.JacksonConfig;
import com.agent.workflow.AgentGraph;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具的记忆 ID 形参（端到端，本地平台模拟模型发起工具调用）：
 * 标注 {@code @AgentMemoryId} 的形参由 SDK 注入当前记忆 ID，与记忆读写同键；
 * 记忆 ID 可在记忆拦截器中覆盖。
 */
@Timeout(60)
class AgentMemoryIdTest {

    /** 记录收到的记忆 ID 的注解工具。 */
    static class TodoTools {

        final AtomicReference<String> idSeen = new AtomicReference<>();

        @AgentTool(name = "todos", description = "查询当前用户的待办")
        public String todos(@AgentMemoryId String memoryId,
                            @AgentToolParam(description = "待办状态") String status) {
            idSeen.set(memoryId);
            return "memoryId=" + memoryId + ",status=" + status;
        }
    }

    /** 覆盖记忆 ID 的记忆拦截器：记忆读写与工具形参统一取上下文里的用户。 */
    static class UserMemoryInterceptor extends MemoryInterceptor {

        UserMemoryInterceptor(MemoryStore store) {
            super(store, null);
        }

        @Override
        protected String memoryId(InterceptorContext ctx) {
            return "user-" + ctx.<String>attr("userId");
        }
    }

    /** 把宿主当前用户放进调用上下文的拦截器（先于记忆拦截器执行）。 */
    static class UserInterceptor implements Interceptor {

        @Override
        public Mono<com.agent.contract.ChatRequest> before(com.agent.contract.ChatRequest in, InterceptorContext ctx) {
            ctx.attr("userId", "7");
            return Mono.just(in);
        }

        @Override
        public Flux<com.agent.contract.ChatEvent> after(Flux<com.agent.contract.ChatEvent> events,
                                                        InterceptorContext ctx) {
            return events;
        }
    }

    /** 平台脚本：请求里已带工具结果则直接作答，否则发起 todos 工具调用。 */
    private static LocalPlatform platform() throws InterruptedException {
        return LocalPlatform.start((streaming, body) -> {
            if (body.contains("\"role\":\"tool\"")) {
                return streaming ? LocalPlatform.Reply.sse("好的。") : LocalPlatform.Reply.chat("好的。");
            }
            return streaming ? LocalPlatform.Reply.toolCallStream("call_1", "todos", "{\"status\":\"open\"}")
                    : LocalPlatform.Reply.toolCall("call_1", "todos", "{\"status\":\"open\"}");
        });
    }

    /** 不存任何东西、只记录写入键的记忆存储。 */
    private static MemoryStore recordingMemory(List<String> savedKeys) {
        return new MemoryStore() {
            @Override
            public void save(String namespace, String key, Object data, MemoryTier tier) {
                savedKeys.add(key);
            }

            @Override
            public <T> Optional<T> load(String namespace, String key, Class<T> type, MemoryTier tier) {
                return Optional.empty();
            }

            @Override
            public void forget(String namespace, String key, MemoryTier tier) {
            }
        };
    }

    private static Agent.Builder builder(LocalPlatform platform, TodoTools todos) {
        return Agent.builder()
                .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                        .baseUrl(platform.baseUrl())
                        .apiKey("k")
                        .build())
                .defaultModel("local:gpt-x")
                .tools(todos);
    }

    private static JsonNode request(String body) {
        try {
            return JacksonConfig.mapper().readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 记忆写回是异步的：等到有写入或超时。 */
    private static void awaitSaved(List<String> savedKeys) throws InterruptedException {
        for (int i = 0; savedKeys.isEmpty() && i < 200; i++) {
            Thread.sleep(25);
        }
    }

    @Test
    void toolReceivesTheMemoryIdAndItIsNotAModelArgument() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            List<String> savedKeys = new CopyOnWriteArrayList<>();
            TodoTools todos = new TodoTools();
            try (Agent agent = builder(platform, todos).memoryStore(recordingMemory(savedKeys)).build()) {
                assertThat(agent.chat("我的待办").memory().sessionId("s-42").write()).isEqualTo("好的。");
                awaitSaved(savedKeys);

                // 形参拿到的是本次调用的记忆 ID，与记忆写入的键相同
                assertThat(todos.idSeen).hasValue("s-42");
                assertThat(savedKeys).containsExactly("s-42");
                // 模型只生成 status；执行结果带着注入的记忆 ID 回填
                List<String> requests = platform.requests();
                assertThat(requests).hasSize(2);
                JsonNode parameters = request(requests.get(0)).path("tools").get(0).path("function").path("parameters");
                assertThat(parameters.path("properties").has("memoryId")).isFalse();
                assertThat(parameters.path("required").toString()).isEqualTo("[\"status\"]");
                assertThat(requests.get(1)).contains("memoryId=s-42,status=open");
            }
        }
    }

    @Test
    void memoryIdDefaultsToTheNamespaceAndFlowsOnTheStreamingPath() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            List<String> savedKeys = new CopyOnWriteArrayList<>();
            TodoTools todos = new TodoTools();
            try (Agent agent = builder(platform, todos).memoryStore(recordingMemory(savedKeys)).build()) {
                // 流程节点走流式协议：工具调用以增量帧下发；未指定 sessionId 时记忆 ID 为命名空间（模型级共享）
                AgentGraph graph = new AgentGraph(agent).start("question").node("answer").end("answer");
                String result = graph.execute().input("question", "我的待办").output();
                assertThat(result).isEqualTo("好的。");
                awaitSaved(savedKeys);

                assertThat(todos.idSeen).hasValue("local:gpt-x");
                assertThat(savedKeys).containsExactly("local:gpt-x");
            }
        }
    }

    @Test
    void memoryIdCanBeOverriddenInTheMemoryInterceptor() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            List<String> savedKeys = new CopyOnWriteArrayList<>();
            TodoTools todos = new TodoTools();
            try (Agent agent = builder(platform, todos)
                    .addInterceptor(new UserInterceptor())
                    .addInterceptor(new UserMemoryInterceptor(recordingMemory(savedKeys)))
                    .build()) {
                assertThat(agent.chat("我的待办").write()).isEqualTo("好的。");
                awaitSaved(savedKeys);

                // 覆盖后的取值同时作用于工具形参与记忆写入
                assertThat(todos.idSeen).hasValue("user-7");
                assertThat(savedKeys).containsExactly("user-7");
            }
        }
    }

    @Test
    void withoutMemoryTheMemoryIdIsNull() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            TodoTools todos = new TodoTools();
            // 没有记忆存储：不装配记忆拦截器，记忆 ID 形参为 null
            try (Agent agent = builder(platform, todos).build()) {
                assertThat(agent.chat("我的待办").write()).isEqualTo("好的。");

                assertThat(todos.idSeen.get()).isNull();
            }
        }
    }
}
