package com.agent;

import com.agent.contract.ChatEvent;
import com.agent.contract.ChatRequest;
import com.agent.contract.ChatResponse;
import com.agent.contract.Message;
import com.agent.contract.Tool;
import com.agent.contract.ToolCall;
import com.agent.contract.Usage;
import com.agent.executor.AbstractModelExecutor;
import com.agent.executor.ModelExecutorFactory;
import com.agent.memory.MemoryConsolidator;
import com.agent.memory.MemoryStore;
import com.agent.model.ModelConfig;
import com.agent.model.ModelRegistry;
import com.agent.model.Provider;
import com.agent.output.Conversation;
import com.agent.pipeline.InterceptorChain;
import com.agent.pipeline.InterceptorContext;
import com.agent.pipeline.impl.MemoryInterceptor;
import com.agent.pipeline.impl.RagInterceptor;
import com.agent.pipeline.impl.SkillInjectInterceptor;
import com.agent.skill.SkillManager;
import com.agent.pool.ChatEventPool;
import com.agent.pool.PooledTokenEvent;
import com.agent.rag.RagStore;
import com.agent.resilience.ResilienceManager;
import com.agent.tool.ToolExecutor;
import com.agent.transport.NettyHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 对外唯一门面：选择 provider:model、组织输入、暴露四种输出终结方式。
 * 作为 Spring Boot Starter 装配时读取宿主 {@code spring.agent.*} 配置。
 */
public final class Agent implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Agent.class);

    private final AgentConfig config;
    private final NettyHttpClient http;
    private final ResilienceManager resilience;
    private final ToolExecutor toolExecutor;
    private final InterceptorChain pipeline;
    /** 工具定义注册表：名称 → 定义（供对话默认自动加载）。 */
    private final java.util.Map<String, com.agent.contract.ToolSpec> toolSpecs = new java.util.LinkedHashMap<>();
    /** 延迟工具源（Spring Bean 顺序解耦）：首次对话时解析注册。 */
    private final List<java.util.function.Supplier<List<Tool>>> toolSources = new ArrayList<>();
    /** 执行器按 ProviderType 实例级缓存：避免每请求分配（生命周期随 Agent，不跨 Agent 共享）。 */
    private final java.util.concurrent.ConcurrentHashMap<com.agent.model.ProviderType, AbstractModelExecutor> executors =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 聚合路径的 TokenEvent 池走 ThreadLocal：线程内复用、无跨线程锁竞争。 */
    private static final ThreadLocal<ChatEventPool> TOKEN_POOL =
            ThreadLocal.withInitial(() -> new ChatEventPool(64));

    Agent(AgentConfig config) {
        this.config = config;
        this.http = new NettyHttpClient(config.transport());
        this.resilience = new ResilienceManager(config.resilience());
        this.toolExecutor = new ToolExecutor();
        List<com.agent.pipeline.Interceptor> interceptors = new ArrayList<>(config.interceptors());
        // Builder 模式下注册了 MemoryStore/RagStore 时自动补齐内置拦截器（Spring 装配在 AutoConfiguration 完成）
        MemoryStore memory = config.memoryStore();
        if (memory != null && interceptors.stream().noneMatch(i -> i instanceof MemoryInterceptor)) {
            MemoryConsolidator consolidator = config.memoryConsolidator();
            interceptors.add(new MemoryInterceptor(memory, consolidator));
        }
        RagStore rag = config.ragStore();
        if (rag != null && interceptors.stream().noneMatch(i -> i instanceof RagInterceptor)) {
            interceptors.add(new RagInterceptor(rag, config.ragTopK()));
        }
        // 技能注入：Spring 装配显式提供拦截器；Builder 模式下有 SkillManager 时自动补齐已注册技能清单
        SkillManager skills = config.skillManager();
        if (skills != null && interceptors.stream().noneMatch(i -> i instanceof SkillInjectInterceptor)) {
            String registry = skills.all().stream()
                    .map(s -> "## " + s.name() + "（" + s.id() + "）\n" + s.description())
                    .collect(java.util.stream.Collectors.joining("\n\n"));
            interceptors.add(new SkillInjectInterceptor(registry.isBlank() ? List.of() : List.of(registry)));
        }
        this.pipeline = new InterceptorChain(interceptors);
    }

    // ------------------------------------------------------------ 门面 API

    /** 不触发调用，返回 Conversation，必须接终结方式。 */
    public Conversation chat(String prompt) {
        return new Conversation(this, prompt);
    }

    public Conversation chat(ChatRequest request) {
        return new Conversation(this, request);
    }

    public String write(String prompt) {
        return chat(prompt).write();
    }

    public <T> T write(String prompt, Class<T> type) {
        return chat(prompt).write(type);
    }

    public com.agent.output.AgentFile write(String prompt, com.agent.output.AgentFileRef fileRef) {
        return chat(prompt).write(fileRef);
    }

    /** 注册工具处理函数（无定义说明，不参与默认自动加载）。 */
    public void registerTool(String name, Function<ToolCall, String> handler) {
        toolExecutor.register(name, handler);
    }

    /**
     * 声明式注册工具：传入 {@link Tool} 实现（推荐用注解定义后经
     * {@link Builder#tools(Object...)} / {@link Builder#toolSource(java.util.function.Supplier)}
     * 注册），定义与执行逻辑同时登记，供对话默认自动加载。
     */
    public void registerTool(Tool tool) {
        if (toolSpecs.containsKey(tool.name())) {
            log.warn("工具重复注册，后者覆盖: {}", tool.name());
        }
        toolExecutor.register(tool.name(), call -> tool.execute(call.arguments()));
        toolSpecs.put(tool.name(), tool.spec());
    }

    /** 注册延迟工具源：Bean 初始化顺序不确定时（Spring 自动装配）由首次对话统一解析。 */
    public void registerToolSource(java.util.function.Supplier<List<Tool>> source) {
        toolSources.add(source);
    }

    /** 全部已注册工具定义（含延迟源解析结果），供对话默认自动加载。 */
    public List<com.agent.contract.ToolSpec> toolSpecs() {
        synchronized (toolSources) {
            if (!toolSources.isEmpty()) {
                toolSources.forEach(s -> s.get().forEach(this::registerTool));
                toolSources.clear();
            }
        }
        return List.copyOf(toolSpecs.values());
    }

    public ToolExecutor tools() {
        return toolExecutor;
    }

    /** 内部：拦截器链（测试诊断用）。 */
    InterceptorChain pipeline() {
        return pipeline;
    }

    public ResilienceManager resilience() {
        return resilience;
    }

    public AgentConfig config() {
        return config;
    }

    @Override
    public void close() {
        MemoryConsolidator consolidator = config.memoryConsolidator();
        if (consolidator != null) {
            consolidator.close();
        }
        http.close();
    }

    // ------------------------------------------------------------ 执行内部

    public ModelConfig resolveModel(Conversation c) {
        String ref = c.using() != null ? c.using() : config.defaultModel();
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException("未指定模型：请配置 spring.agent.default-model 或使用 .using(\"provider:model\")");
        }
        return config.registry().resolve(ref);
    }

    public String resolvedRef(Conversation c) {
        return resolveModel(c).ref();
    }

    public Flux<ChatEvent> executeEvents(Conversation c, boolean stream) {
        ModelConfig model = resolveModel(c);
        Provider provider = config.registry().providers().require(model.provider());
        ChatRequest request = c.toRequest(stream, false);
        return doExecute(provider, model, request, c);
    }

    public ChatResponse blockingResponse(Conversation c, boolean json) {
        ModelConfig model = resolveModel(c);
        Provider provider = config.registry().providers().require(model.provider());
        ChatRequest request = c.toRequest(false, json);
        List<ChatEvent> events = doExecute(provider, model, request, c).collectList().block();
        return aggregate(events);
    }

    private Flux<ChatEvent> doExecute(Provider provider, ModelConfig model, ChatRequest request) {
        return doExecute(provider, model, request, null);
    }

    private Flux<ChatEvent> doExecute(Provider provider, ModelConfig model, ChatRequest request,
                                      Conversation conversation) {
        InterceptorContext ctx = new InterceptorContext(model.ref(), model, this);
        String userPrompt = lastUserPrompt(request);
        if (userPrompt != null) {
            ctx.attr("memory.userPrompt", userPrompt);
        }
        if (conversation != null) {
            // 请求级 RAG / 记忆选项：经上下文传递给对应功能拦截器
            ctx.attr(com.agent.pipeline.impl.RagInterceptor.OPTIONS_KEY, conversation.ragOptions());
            ctx.attr(com.agent.pipeline.impl.MemoryInterceptor.OPTIONS_KEY, conversation.memoryOptions());
        }
        AbstractModelExecutor executor = executors.computeIfAbsent(provider.type(),
                t -> ModelExecutorFactory.create(t, http, resilience, toolExecutor));
        return executor.execute(provider, model, request, ctx, pipeline);
    }

    private String lastUserPrompt(ChatRequest request) {
        List<Message> messages = request.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role() == Message.Role.USER) {
                return messages.get(i).content();
            }
        }
        return null;
    }

    static ChatResponse aggregate(List<ChatEvent> events) {
        StringBuilder content = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();
        Usage usage = Usage.zero();
        String finishReason = "stop";
        boolean sawDone = false;
        // TokenEvent 高频短命：聚合路径经 ThreadLocal 对象池复用载体，无跨线程竞争
        ChatEventPool pool = TOKEN_POOL.get();
        if (events != null) {
            for (ChatEvent e : events) {
                if (e instanceof ChatEvent.TokenEvent t) {
                    PooledTokenEvent pooled = pool.borrow(t.delta() == null ? "" : t.delta(), t.timestamp());
                    content.append(pooled.delta());
                    pool.recycle(pooled);
                } else if (e instanceof ChatEvent.ToolCallCompleteEvent tc) {
                    toolCalls.add(new ToolCall(tc.id(), tc.name(), tc.arguments()));
                } else if (e instanceof ChatEvent.UsageEvent u) {
                    usage = usage.plus(new Usage(u.promptTokens(), u.completionTokens(), u.totalTokens()));
                } else if (e instanceof ChatEvent.DoneEvent d) {
                    finishReason = d.finishReason();
                    sawDone = true;
                }
            }
        }
        return new ChatResponse(content.toString(), toolCalls, usage, finishReason, !sawDone);
    }

    // ------------------------------------------------------------ Builder

    public static Builder builder() {
        return new Builder();
    }

    /** 门面 Builder：委托 AgentConfig.Builder，build 产出 Agent。 */
    public static final class Builder {

        private final AgentConfig.Builder cb = AgentConfig.builder();
        private final java.util.List<Tool> tools = new ArrayList<>();
        private final java.util.List<java.util.function.Supplier<List<Tool>>> toolSources = new ArrayList<>();

        public Builder registerProvider(Provider provider) {
            cb.registerProvider(provider);
            return this;
        }

        public Builder registerModel(ModelConfig model) {
            cb.registerModel(model);
            return this;
        }

        public Builder defaultModel(String providerModel) {
            cb.defaultModel(providerModel);
            return this;
        }

        public Builder modelRegistry(ModelRegistry modelRegistry) {
            cb.modelRegistry(modelRegistry);
            return this;
        }

        public Builder addInterceptor(com.agent.pipeline.Interceptor interceptor) {
            cb.addInterceptor(interceptor);
            return this;
        }

        public Builder transport(com.agent.transport.NettyHttpConfig config) {
            cb.transport(config);
            return this;
        }

        public Builder resilience(com.agent.resilience.ResilienceConfig config) {
            cb.resilience(config);
            return this;
        }

        public Builder memoryStore(MemoryStore store) {
            cb.memoryStore(store);
            return this;
        }

        public Builder memoryConfig(com.agent.memory.MemoryConfig config) {
            cb.memoryConfig(config);
            return this;
        }

        public Builder memoryConsolidator(MemoryConsolidator consolidator) {
            cb.memoryConsolidator(consolidator);
            return this;
        }

        public Builder ragStore(RagStore store) {
            cb.ragStore(store);
            return this;
        }

        public Builder ragTopK(int topK) {
            cb.ragTopK(topK);
            return this;
        }

        public Builder gate(boolean enabled, String model) {
            cb.gate(enabled, model);
            return this;
        }

        public Builder skillManager(com.agent.skill.SkillManager manager) {
            cb.skillManager(manager);
            return this;
        }

        /** 声明式注册工具：{@code Tool} 实现或经 {@link #tools(Object...)} 注册注解工具。 */
        public Builder tool(Tool tool) {
            tools.add(tool);
            return this;
        }

        /**
         * 注解工具注册（推荐）：扫描对象中带 {@code @AgentTool} 的 public 方法，
         * 每个方法成为一个工具（含功能描述与出入参说明）。
         */
        public Builder tools(Object... annotatedBeans) {
            for (Object bean : annotatedBeans) {
                tools.addAll(com.agent.tool.ToolAnnotations.scan(bean));
            }
            return this;
        }

        /** 延迟工具源（Spring 场景解耦 Bean 初始化顺序），首次对话时解析注册。 */
        public Builder toolSource(java.util.function.Supplier<List<Tool>> source) {
            toolSources.add(source);
            return this;
        }

        public Agent build() {
            Agent agent = new Agent(cb.build());
            tools.forEach(agent::registerTool);
            toolSources.forEach(agent::registerToolSource);
            return agent;
        }
    }
}
