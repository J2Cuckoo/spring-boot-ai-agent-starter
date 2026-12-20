package com.agent.output;

import com.agent.Agent;
import com.agent.contract.AgentException;
import com.agent.contract.ChatRequest;
import com.agent.contract.ErrorCodes;
import com.agent.contract.Message;
import com.agent.contract.ToolSpec;
import com.agent.resilience.TimeoutOverrides;
import com.agent.serialize.JacksonConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 输出终结 DSL：中间配置方法后必须接且只接一种终结方式。
 * <pre>{@code
 * agent.chat("你好").systemTemplate("你是{role}").variable("role","架构师")
 *      .temperature(0.3).write();
 * }</pre>
 */
public final class Conversation {

    private final Agent agent;
    private final String prompt;
    private final ChatRequest base;           // chat(ChatRequest) 形态
    private final List<String> extraSystem = new ArrayList<>();

    private String system;
    private String systemTemplate;
    private final Map<String, Object> variables = new LinkedHashMap<>();
    private Double temperature;
    private Integer maxTokens;
    private Boolean thinking;
    private String using;
    private Duration requestTimeout;
    private Duration firstTokenTimeout;
    private Duration interEventIdle;
    private final List<String> skills = new ArrayList<>();
    private final List<ToolSpec> tools = new ArrayList<>();
    /** 显式声明过工具（tool/tools）后不再自动注入全部注册工具。 */
    private boolean explicitTools;
    private boolean terminated;
    private boolean streamMode;

    public Conversation(Agent agent, String prompt) {
        this.agent = agent;
        this.prompt = prompt;
        this.base = null;
    }

    public Conversation(Agent agent, ChatRequest base) {
        this.agent = agent;
        this.prompt = null;
        this.base = base;
        if (!base.tools().isEmpty()) {
            tools.addAll(base.tools());
            explicitTools = true;
        }
    }

    // ------------------------------------------------------------ 中间配置

    public Conversation system(String system) {
        requireActive();
        this.system = system;
        return this;
    }

    public Conversation systemTemplate(String template) {
        requireActive();
        this.systemTemplate = template;
        return this;
    }

    public Conversation variable(String key, Object value) {
        requireActive();
        variables.put(key, value);
        return this;
    }

    public Conversation variables(Map<String, Object> vars) {
        requireActive();
        variables.putAll(vars);
        return this;
    }

    public Conversation temperature(double t) {
        requireActive();
        this.temperature = Double.valueOf(t);
        return this;
    }

    public Conversation maxTokens(int n) {
        requireActive();
        this.maxTokens = Integer.valueOf(n);
        return this;
    }

    /** 开启或关闭本次调用的思考模式；不指定时沿用模型配置，模型也未配置则由平台决定。 */
    public Conversation thinking(boolean enabled) {
        requireActive();
        this.thinking = enabled;
        return this;
    }

    public Conversation tool(ToolSpec tool) {
        requireActive();
        tools.add(tool);
        explicitTools = true;
        return this;
    }

    /** 声明式工具：直接传 {@link com.agent.contract.Tool} 实现，内部取 {@code tool.spec()}。 */
    public Conversation tool(com.agent.contract.Tool tool) {
        requireActive();
        tools.add(tool.spec());
        explicitTools = true;
        return this;
    }

    /**
     * 指定本次对话可用工具：只加载列出的工具（按已注册工具名解析），未列出的不提供给模型。
     * 未注册名称直接报错并给出可用列表。与此相对，不调用本方法则默认自动加载全部注册工具。
     */
    public Conversation tools(String... names) {
        requireActive();
        List<com.agent.contract.ToolSpec> all = agent.toolSpecs();
        List<com.agent.contract.ToolSpec> selected = new ArrayList<>(names.length);
        for (String n : names) {
            com.agent.contract.ToolSpec s = all.stream()
                    .filter(t -> t.name().equals(n))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未注册工具: " + n
                            + "（可用: " + all.stream().map(com.agent.contract.ToolSpec::name).toList() + "）"));
            selected.add(s);
        }
        tools.clear();
        tools.addAll(selected);
        explicitTools = true;
        return this;
    }

    public Conversation using(String providerModel) {
        requireActive();
        this.using = providerModel;
        return this;
    }

    /** 用 {@link com.agent.model.ModelRef} 配置对象指定模型，替代硬编码字符串。 */
    public Conversation using(com.agent.model.ModelRef modelRef) {
        requireActive();
        this.using = modelRef.ref();
        return this;
    }

    /**
     * 按档位指定模型：走唯一开启 {@code turn: true} 的 provider 下以 {@code type} 声明的该档位模型。
     * 未配置档位（无 turn）时立即报错；静默回落默认模型请用 {@code agent.chat(prompt, ModelTier)}。
     */
    public Conversation using(com.agent.model.ModelTier tier) {
        requireActive();
        this.using = agent.tierRef(tier);
        return this;
    }

    /** 本次调用单次尝试的首响应超时（覆盖全局 firstTokenTimeout；0 或负值关闭，null 沿用全局）。 */
    public Conversation firstTokenTimeout(Duration timeout) {
        requireActive();
        this.firstTokenTimeout = timeout;
        return this;
    }

    /** 本次调用总超时，含重试（覆盖全局 requestTimeout；0 或负值关闭，null 沿用全局）。 */
    public Conversation requestTimeout(Duration timeout) {
        requireActive();
        this.requestTimeout = timeout;
        return this;
    }

    /** 本次调用流式帧间空闲超时（覆盖全局 interEventIdle；0 或负值关闭，null 沿用全局）。 */
    public Conversation interEventIdle(Duration timeout) {
        requireActive();
        this.interEventIdle = timeout;
        return this;
    }

    /**
     * 显式指定本次对话运用的已加载技能（按技能标识）：文档技能直接预激活注入上下文并记录日志，
     * 不受 JSON 输出模式或模型不支持工具调用的限制。
     */
    public Conversation skill(String... skillIds) {
        requireActive();
        if (skillIds != null) {
            for (String id : skillIds) {
                if (id != null && !id.isBlank() && !skills.contains(id.trim())) {
                    skills.add(id.trim());
                }
            }
        }
        return this;
    }

    /** 本次对话显式声明的技能标识列表。 */
    public List<String> skills() {
        return List.copyOf(skills);
    }

    /** 本次调用的超时覆盖（未设置时返回 {@link TimeoutOverrides#NONE}）。 */
    public TimeoutOverrides timeoutOverrides() {
        if (requestTimeout == null && firstTokenTimeout == null && interEventIdle == null) {
            return TimeoutOverrides.NONE;
        }
        return new TimeoutOverrides(requestTimeout, firstTokenTimeout, interEventIdle);
    }

    // ------------------------------------------------------------ 请求级 RAG / 记忆设置

    private RagSettings ragSettings;
    private MemorySettings memorySettings;

    /** 请求级 RAG 设置：{@code .rag().maxResults(5).minScore(0.6)...}（须全局已装配 RAG 拦截器）。 */
    public RagSettings rag() {
        requireActive();
        if (ragSettings == null) {
            ragSettings = new RagSettings(this);
        }
        return ragSettings;
    }

    /** consumer 形式：{@code .rag(r -> r.maxResults(5))}，配置完回到 Conversation。 */
    public Conversation rag(java.util.function.Consumer<RagSettings> configurer) {
        requireActive();
        configurer.accept(rag());
        return this;
    }

    /** 请求级记忆设置：{@code .memory().tier(MemoryTier.SHORT_TERM)...}（须全局已装配记忆拦截器）。 */
    public MemorySettings memory() {
        requireActive();
        if (memorySettings == null) {
            memorySettings = new MemorySettings(this);
        }
        return memorySettings;
    }

    /** consumer 形式：{@code .memory(m -> m.tier(MemoryTier.LONG_TERM))}，配置完回到 Conversation。 */
    public Conversation memory(java.util.function.Consumer<MemorySettings> configurer) {
        requireActive();
        configurer.accept(memory());
        return this;
    }

    /** 请求级 RAG 选项（未配置为默认）。 */
    public com.agent.rag.RagOptions ragOptions() {
        return ragSettings == null ? com.agent.rag.RagOptions.DEFAULT : ragSettings.toOptions();
    }

    /** 请求级记忆选项（未配置为默认）。 */
    public com.agent.memory.MemoryOptions memoryOptions() {
        return memorySettings == null ? com.agent.memory.MemoryOptions.DEFAULT : memorySettings.toOptions();
    }

    Conversation extraSystem(String instruction) {
        extraSystem.add(instruction);
        return this;
    }

    // ------------------------------------------------------------ 终结 API（互斥，write 永远是结尾）

    /** 阻塞聚合为纯字符串（默认写法）。 */
    public String write() {
        requireActive();
        markTerminated();
        return agent.blockingResponse(this, false).content();
    }

    /** 阻塞，注入 JSON 约束并反序列化为目标类型；失败自动纠偏一次，仍失败抛 {@link JsonOutputException}。 */
    public <T> T write(Class<T> type) {
        requireActive();
        markTerminated();
        return blockingJson(type);
    }

    /** 阻塞，把结果以普通文本直接写入文件，返回 {@link AgentFile} 元数据。 */
    public AgentFile write(AgentFileRef fileRef) {
        requireActive();
        markTerminated();
        return new ResponseFileWriter().write(fileRef, agent.blockingResponse(this, false).content());
    }

    /** 进入流式订阅阶段：{@code .stream().subscribe(回调).write()}——
     * subscribe 声明在 stream 之后、write 之前，write 仍是绝对结尾（阻塞至流消费完毕）。 */
    public StreamingConversation stream() {
        requireActive();
        this.streamMode = true;
        return new StreamingConversation(this);
    }

    // ------------------------------------------------------------ 内部复用（供流式句柄与终结方法共享）

    <T> T blockingJson(Class<T> type) {
        // 注解驱动的字段约束：目标 POJO 的字段必须标注 @AgentJsonFormatFiled（AgentJsonSchema 负责校验）
        String schema = AgentJsonSchema.schemaInstructionFor(type);
        Conversation target = schema == null ? this : this.extraSystem(schema);
        TimeoutOverrides baseOverrides = timeoutOverrides();
        Duration totalBudget = agent.effectiveRequestTimeout(baseOverrides);
        boolean hasBudget = totalBudget != null && !totalBudget.isZero() && !totalBudget.isNegative();
        long startNanos = hasBudget ? System.nanoTime() : 0L;
        String raw = agent.blockingResponse(target, true, baseOverrides).content();
        try {
            return JacksonConfig.mapper().readValue(stripCodeFence(raw), type);
        } catch (Exception first) {
            TimeoutOverrides retryOverrides = baseOverrides;
            if (hasBudget) {
                Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                Duration remaining = totalBudget.minus(elapsed);
                if (remaining.compareTo(Duration.ofMillis(1)) < 0) {
                    throw new AgentException(ErrorCodes.TIMEOUT,
                            "请求总超时（" + totalBudget.toMillis() + "ms）", false);
                }
                retryOverrides = baseOverrides.withRequestTimeout(remaining);
            }
            String hint = "上一次输出非法 JSON（" + first.getMessage() + "）。只输出符合该结构的合法 JSON。";
            String retry = agent.blockingResponse(target.extraSystem(hint), true, retryOverrides).content();
            return parseStrict(retry, type, raw);
        }
    }

    /** 解析 JSON，失败抛 {@link JsonOutputException}（originalRaw 保留首次原文便于诊断）。 */
    public static <T> T parseStrict(String json, Class<T> type, String originalRaw) {
        try {
            return JacksonConfig.mapper().readValue(stripCodeFence(json), type);
        } catch (Exception e) {
            throw new JsonOutputException(e.getMessage(), originalRaw);
        }
    }

    // ------------------------------------------------------------ 内部

    public Agent agent() {
        return agent;
    }

    public String using() {
        return using;
    }

    public ChatRequest toRequest(boolean stream, boolean json) {
        ChatRequest.Builder b = base != null ? base.toBuilder() : ChatRequest.builder();
        List<Message> messages = new ArrayList<>(base != null
                ? base.messages()
                : List.of(Message.user(prompt)));
        String sys = system != null ? system
                : systemTemplate != null ? renderTemplate(systemTemplate, variables)
                : null;
        StringBuilder sb = new StringBuilder();
        if (sys != null) {
            sb.append(sys).append('\n');
        }
        for (String extra : extraSystem) {
            sb.append(extra).append('\n');
        }
        if (json) {
            sb.append("只输出合法 JSON。");
        }
        String fullSystem = sb.isEmpty() ? null : sb.toString();
        if (fullSystem != null) {
            if (!messages.isEmpty() && messages.get(0).role() == Message.Role.SYSTEM) {
                messages.set(0, Message.system(messages.get(0).content() + "\n" + fullSystem));
            } else {
                messages.add(0, Message.system(fullSystem));
            }
        }
        b.messages(messages);
        b.stream(stream);
        if (json) {
            b.responseFormat("json");
        }
        if (temperature != null) {
            b.temperature(temperature);
        }
        if (maxTokens != null) {
            b.maxTokens(maxTokens);
        }
        if (thinking != null) {
            b.thinking(thinking);
        }
        if (explicitTools) {
            if (!tools.isEmpty()) {
                b.tools(tools);
            }
        } else {
            // 默认自动加载：全部注册工具提供给模型，由模型自行选择调用
            List<ToolSpec> auto = agent.toolSpecs();
            if (!auto.isEmpty()) {
                b.tools(auto);
            }
        }
        return b.build();
    }

    private void requireActive() {
        if (terminated) {
            throw new IllegalStateException("Conversation 已终结：输出方式互斥，一条链只能以一种 write 收尾");
        }
        if (streamMode) {
            throw new IllegalStateException("已进入流式模式（.stream()），请在 .subscribe(...) 之后以 .write() 结尾");
        }
    }

    void markTerminated() {
        this.terminated = true;
    }

    static String renderTemplate(String template, Map<String, Object> vars) {
        String out = template;
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", String.valueOf(e.getValue()));
        }
        return out;
    }

    public static String stripCodeFence(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("```")) {
            int firstLine = s.indexOf('\n');
            if (firstLine > 0) {
                s = s.substring(firstLine + 1);
            }
            int fence = s.lastIndexOf("```");
            if (fence >= 0) {
                s = s.substring(0, fence);
            }
            s = s.trim();
        }
        return s;
    }
}
