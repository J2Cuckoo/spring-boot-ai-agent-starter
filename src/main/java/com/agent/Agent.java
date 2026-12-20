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
import com.agent.pipeline.impl.TimeoutInterceptor;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillTool;
import com.agent.rag.RagStore;
import com.agent.resilience.ResilienceManager;
import com.agent.resilience.TimeoutOverrides;
import com.agent.tool.ToolExecutor;
import com.agent.transport.NettyHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.time.Duration;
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
    /** true 表示由本 Agent 自行创建的客户端，close() 时负责释放；外部注入的由宿主管理生命周期。 */
    private final boolean ownsHttp;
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
    /** 工具注册锁：toolSpecs 与延迟源的读写收敛到同一把锁（对话线程与注册线程并发安全）。 */
    private final Object toolLock = new Object();

    Agent(AgentConfig config) {
        this.config = config;
        if (config.httpClient() != null) {
            this.http = config.httpClient();
            this.ownsHttp = false;
        } else {
            this.http = new NettyHttpClient(config.transport());
            this.ownsHttp = true;
        }
        this.resilience = config.resilienceManager() != null
                ? config.resilienceManager()
                : new ResilienceManager(config.resilience());
        // 档位校验：turn=true 的 provider 四档必须齐全（Builder 模式与 Spring 装配一致，启动即报）
        config.registry().validateTiers();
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
        // 技能：Builder 模式下配置了 SkillManager 时，已注册技能以 use_skill 工具提供给模型（模型按语义调用）
        SkillManager skills = config.skillManager();
        if (skills != null && interceptors.stream().noneMatch(i -> i instanceof SkillTool)) {
            SkillTool skillTool = new SkillTool(List.of(), skills);
            if (!skillTool.isEmpty()) {
                registerTool(skillTool);
                interceptors.add(skillTool);
            }
        }
        this.pipeline = new InterceptorChain(interceptors);
    }

    // ------------------------------------------------------------ 门面 API

    /** 不触发调用，返回 Conversation，必须接终结方式。 */
    public Conversation chat(String prompt) {
        return new Conversation(this, prompt);
    }

    /**
     * 按档位开启对话：任一 provider 开启 {@code turn: true} 时用对应档位模型，
     * 未配置档位时回落默认模型（内部自动路由用，显式指定请用 {@code conversation.using(ModelTier)}）。
     */
    public Conversation chat(String prompt, com.agent.model.ModelTier tier) {
        Conversation conversation = chat(prompt);
        String ref = tier == null ? null : tierRefOrNull(tier);
        if (ref != null) {
            conversation.using(ref);
        }
        return conversation;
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
        synchronized (toolLock) {
            toolExecutor.register(name, handler);
        }
    }

    /**
     * 声明式注册工具：传入 {@link Tool} 实现（推荐用注解定义后经
     * {@link Builder#tools(Object...)} / {@link Builder#toolSource(java.util.function.Supplier)}
     * 注册），定义与执行逻辑同时登记，供对话默认自动加载。
     */
    public void registerTool(Tool tool) {
        synchronized (toolLock) {
            if (toolSpecs.containsKey(tool.name())) {
                log.warn("工具重复注册，后者覆盖: {}", tool.name());
            }
            toolExecutor.register(tool);
            toolSpecs.put(tool.name(), tool.spec());
        }
    }

    /** 注册延迟工具源：Bean 初始化顺序不确定时（Spring 自动装配）由首次对话统一解析。 */
    public void registerToolSource(java.util.function.Supplier<List<Tool>> source) {
        synchronized (toolLock) {
            toolSources.add(source);
        }
    }

    /** 全部已注册工具定义（含延迟源解析结果），供对话默认自动加载。 */
    public List<com.agent.contract.ToolSpec> toolSpecs() {
        synchronized (toolLock) {
            if (!toolSources.isEmpty()) {
                toolSources.forEach(s -> s.get().forEach(this::registerTool));
                toolSources.clear();
            }
            return List.copyOf(toolSpecs.values());
        }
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
        if (ownsHttp) {
            http.close();
        }
    }

    // ------------------------------------------------------------ 执行内部

    public ModelConfig resolveModel(Conversation c) {
        String ref = c.using() != null ? c.using() : config.defaultModel();
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException("未指定模型：请配置 spring.agent.default-provider 与 "
                    + "spring.agent.default-model（或旧版 default-model: provider:别名），或使用 .using(...)"
                    + "；任一 provider 开启 turn: true 时可省略 default-model（默认用 fable 档）");
        }
        return config.registry().resolve(ref);
    }

    /** 档位引用（provider:别名）；未开启 turn 时返回 null，不抛错。 */
    public String tierRefOrNull(com.agent.model.ModelTier tier) {
        return config.registry().tryResolveTier(tier)
                .map(ModelConfig::ref)
                .orElse(null);
    }

    /** 档位引用（provider:别名）；未配置档位（无 turn）时抛 {@link IllegalStateException}。 */
    public String tierRef(com.agent.model.ModelTier tier) {
        return config.registry().resolveTier(tier).ref();
    }

    public String resolvedRef(Conversation c) {
        return resolveModel(c).ref();
    }

    /** 解析本次调用生效的总超时：优先单次覆盖，否则在容错内核或超时拦截器生效时沿用全局配置。 */
    public Duration effectiveRequestTimeout(TimeoutOverrides overrides) {
        if (overrides != null && overrides.requestTimeout() != null) {
            return overrides.requestTimeout();
        }
        boolean timeoutActive = resilience.config().enabled()
                || pipeline.interceptors().stream().anyMatch(i -> i instanceof TimeoutInterceptor);
        return timeoutActive ? resilience.config().requestTimeout() : null;
    }

    public Flux<ChatEvent> executeEvents(Conversation c, boolean stream) {
        ModelConfig model = resolveModel(c);
        Provider provider = config.registry().providers().require(model.provider());
        ChatRequest request = c.toRequest(stream, false);
        return doExecute(provider, model, request, c, c.timeoutOverrides());
    }

    public ChatResponse blockingResponse(Conversation c, boolean json) {
        return blockingResponse(c, json, c.timeoutOverrides());
    }

    public ChatResponse blockingResponse(Conversation c, boolean json, TimeoutOverrides overrides) {
        ModelConfig model = resolveModel(c);
        Provider provider = config.registry().providers().require(model.provider());
        ChatRequest request = c.toRequest(false, json);
        List<ChatEvent> events = doExecute(provider, model, request, c, overrides).collectList().block();
        return aggregate(events);
    }

    private Flux<ChatEvent> doExecute(Provider provider, ModelConfig model, ChatRequest request,
                                      Conversation conversation, TimeoutOverrides overrides) {
        InterceptorContext ctx = new InterceptorContext(model.ref(), model, this);
        String userPrompt = lastUserPrompt(request);
        if (userPrompt != null) {
            ctx.attr("memory.userPrompt", userPrompt);
        }
        if (conversation != null) {
            // 请求级 RAG / 记忆 / 显式技能选项：经上下文传递给对应功能拦截器
            ctx.attr(com.agent.pipeline.impl.RagInterceptor.OPTIONS_KEY, conversation.ragOptions());
            ctx.attr(com.agent.pipeline.impl.MemoryInterceptor.OPTIONS_KEY, conversation.memoryOptions());
            if (!conversation.skills().isEmpty()) {
                boolean hasSkillTool = pipeline.interceptors().stream().anyMatch(i -> i instanceof SkillTool);
                if (!hasSkillTool) {
                    return Flux.error(new IllegalStateException("指定了技能 " + conversation.skills()
                            + "，但当前未加载任何技能（请检查 spring.agent.skills.paths 或 classpath:skills/）"));
                }
                ctx.attr(SkillTool.EXPLICIT_SKILLS_KEY, conversation.skills());
            }
        }
        if (overrides != null && !overrides.isEmpty()) {
            ctx.attr(TimeoutOverrides.CTX_KEY, overrides);
        }
        AbstractModelExecutor executor = executors.computeIfAbsent(provider.type(),
                t -> ModelExecutorFactory.create(t, http, resilience, toolExecutor));
        // 平台回报过「该模型不支持某项请求能力」：进入拦截器链之前就去掉，拦截器看到的就是最终请求
        // （例如不支持工具调用的模型不再附带工具，技能清单也随之不注入）
        ChatRequest effective = executor.limitations().apply(model.ref(), request);
        return executor.execute(provider, model, effective, ctx, pipeline);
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
        if (events != null) {
            for (ChatEvent e : events) {
                if (e instanceof ChatEvent.TokenEvent t) {
                    content.append(t.delta() == null ? "" : t.delta());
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

        public Builder httpClient(NettyHttpClient client) {
            cb.httpClient(client);
            return this;
        }

        public Builder resilience(com.agent.resilience.ResilienceConfig config) {
            cb.resilience(config);
            return this;
        }

        public Builder resilienceManager(ResilienceManager manager) {
            cb.resilienceManager(manager);
            return this;
        }

        public Builder memoryStore(MemoryStore store) {
            cb.memoryStore(store);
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
