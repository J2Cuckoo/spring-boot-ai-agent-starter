package com.agent.config;

import com.agent.Agent;
import com.agent.contract.Tool;
import com.agent.embedding.EmbeddingConfig;
import com.agent.embedding.EmbeddingModel;
import com.agent.embedding.OllamaEmbeddingModel;
import com.agent.embedding.OpenAIEmbeddingModel;
import com.agent.memory.DefaultMemoryStore;
import com.agent.memory.MemoryConfig;
import com.agent.memory.MemoryConsolidator;
import com.agent.memory.MemoryStore;
import com.agent.model.ModelConfig;
import com.agent.model.ModelRegistry;
import com.agent.model.Provider;
import com.agent.model.ProviderRegistry;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.impl.HumanizeInterceptor;
import com.agent.pipeline.impl.LoggingInterceptor;
import com.agent.pipeline.impl.RateLimitInterceptor;
import com.agent.pipeline.impl.RetryInterceptor;
import com.agent.pipeline.impl.TimeoutInterceptor;
import com.agent.rag.RagStore;
import com.agent.resilience.ResilienceConfig;
import com.agent.resilience.ResilienceManager;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillTool;
import com.agent.transport.NettyHttpConfig;
import com.agent.transport.NettyHttpClient;
import com.agent.util.AgentHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * 自动装配：把宿主 {@code spring.agent.*} 配置装配为运行时 Bean。
 * 所有 Bean 带 {@code @ConditionalOnMissingBean}，宿主可覆盖；
 * MemoryStore/RagStore/Interceptor 支持宿主 @Bean 或 ServiceLoader 注册。
 * 依赖宿主 Redis（可选）与 Milvus SDK（可选）：缺失时对应能力自动降级关闭并告警。
 */
@AutoConfiguration
@EnableConfigurationProperties(AgentProperties.class)
// 按名引用而非 class 引用：Spring Boot 4 中该自动装配类已迁移并重命名，
// 两代 FQN 并列声明（排序器对不存在的名字自动忽略），使同一份字节码兼容 Boot 3.x 与 4.x
@AutoConfigureAfter(name = {
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",       // Boot 3.x
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"    // Boot 4.x
})
public class AgentAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgentAutoConfiguration.class);

    /**
     * 注解工具注册表：扫描全部 Bean 中带 {@code @AgentTool} 的 public 方法并登记，
     * 供 Agent 经 toolSource 延迟加载。static 声明避免 BPP 过早实例化。
     */
    @Bean
    @ConditionalOnMissingBean
    public static AnnotatedToolRegistry agentToolRegistry() {
        return new AnnotatedToolRegistry();
    }

    // ------------------------------------------------------------ 传输与容错

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public NettyHttpClient nettyHttpClient(AgentProperties props) {
        AgentProperties.Transport t = props.getTransport();
        return new NettyHttpClient(NettyHttpConfig.builder()
                .workerThreads(t.getWorkerThreads())
                .maxConnectionsPerEndpoint(t.getMaxConnectionsPerEndpoint())
                .maxPendingAcquires(t.getMaxPendingAcquires())
                .acquireTimeoutMs(t.getAcquireTimeoutMs())
                .connectTimeoutMs(t.getConnectTimeoutMs())
                .requestTimeoutMs(t.getRequestTimeoutMs())
                .idleTimeoutSec(t.getIdleTimeoutSec())
                .maxResponseBytes(t.getMaxResponseBytes())
                .maxFrameBytes(t.getMaxFrameBytes())
                .build());
    }

    @Bean
    @ConditionalOnMissingBean
    public ResilienceManager resilienceManager(AgentProperties props) {
        AgentProperties.Resilience r = props.getResilience();
        return new ResilienceManager(ResilienceConfig.builder()
                .enabled(r.isEnabled())
                .retryMaxAttempts(r.getRetryMaxAttempts())
                .retryBackoff(r.getRetryBackoff())
                .requestTimeout(r.getRequestTimeout())
                .firstTokenTimeout(r.getFirstTokenTimeout())
                .interEventIdle(r.getInterEventIdle())
                .breakerEnabled(r.isBreakerEnabled())
                .breakerWindowSize(r.getBreakerWindowSize())
                .breakerFailureRateThreshold(r.getBreakerFailureRateThreshold())
                .breakerWaitDuration(r.getBreakerWaitDuration())
                .rateLimitPermitsPerSecond(r.getRateLimitPermitsPerSecond())
                .rateLimitBurst(r.getRateLimitBurst())
                .build());
    }

    // ------------------------------------------------------------ 注册表

    @Bean
    @ConditionalOnMissingBean
    public ProviderRegistry providerRegistry(AgentProperties props,
                                             org.springframework.core.env.Environment env) {
        ProviderRegistry registry = new ProviderRegistry();
        // 列表结构：每个元素是"provider 名 -> 配置"的单键映射（手动还原，binder 不支持混合列表）
        for (Map.Entry<String, Map<String, Object>> entry :
                ProviderConfigReader.readProviders(env).entrySet()) {
            String name = entry.getKey();
            Map<String, Object> cfg = entry.getValue();
            {
                String type = asString(cfg.get("type"));
                Provider.Builder builder = Provider.builder(name, normalizeProviderType(type, name))
                        .baseUrl(asString(cfg.get("base-url")))
                        // provider 级默认参数：其下未单独配置的模型（含未声明、直接按真实名引用的模型）继承
                        .temperature(asDouble(cfg.get("temperature")))
                        .maxTokens(asInt(cfg.get("max-tokens")))
                        .thinking(asBoolean(cfg.get("thinking")))
                        .thinkingParam(thinkingParamOf(cfg.get("thinking-param"), name))
                        // 档位轮换开关：true 时其下四档（type 声明）模型供 SDK 自动路由，默认 false
                        .turn(asBoolean(cfg.get("turn")));
                String apiKey = asString(cfg.get("api-key"));
                if (apiKey != null) {
                    builder.apiKey(apiKey);
                }
                Object timeout = cfg.get("timeout");
                if (timeout != null && !timeout.toString().isBlank()) {
                    try {
                        builder.timeoutMs(java.time.Duration.parse(
                                timeout.toString().startsWith("PT") ? timeout.toString()
                                        : "PT" + normalizeDuration(timeout.toString())).toMillis());
                    } catch (Exception ignored) {
                        builder.timeoutMs(Long.parseLong(timeout.toString()));
                    }
                }
                Integer maxRetries = asInt(cfg.get("max-retries"));
                if (maxRetries != null) {
                    builder.maxRetries(maxRetries.intValue());
                }
                if (cfg.get("headers") instanceof Map<?, ?> headers && !headers.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> headerMap = (Map<String, String>) headers;
                    builder.headers(headerMap);
                }
                registry.register(builder.build());
            }
        }
        return registry;
    }

    /**
     * 归一化协议格式。支持的写法（大小写不敏感，中划线/下划线等价）：
     * chat-completions / openai-chat-completions / openai（旧） / custom（旧）→ Chat Completions；
     * responses / openai-responses → Responses API；
     * anthropic-messages / claude（旧）→ Anthropic Messages；
     * gemini、ollama。缺省或未识别值（厂商名如 deepseek）按 Chat Completions 处理并告警。
     */
    static com.agent.model.ProviderType normalizeProviderType(String raw, String providerName) {
        if (raw == null || raw.isBlank()) {
            return com.agent.model.ProviderType.OPENAI_CHAT_COMPLETIONS;
        }
        String key = raw.trim().toLowerCase(java.util.Locale.ROOT)
                .replace('_', '-').replace(' ', '-');
        return switch (key) {
            case "chat-completions", "openai-chat-completions", "openai", "custom", "openai-chat" ->
                    com.agent.model.ProviderType.OPENAI_CHAT_COMPLETIONS;
            case "responses", "openai-responses" -> com.agent.model.ProviderType.OPENAI_RESPONSES;
            case "anthropic-messages", "claude", "anthropic", "messages" ->
                    com.agent.model.ProviderType.ANTHROPIC_MESSAGES;
            case "gemini" -> com.agent.model.ProviderType.GEMINI;
            case "ollama" -> com.agent.model.ProviderType.OLLAMA;
            default -> {
                yield com.agent.model.ProviderType.OPENAI_CHAT_COMPLETIONS;
            }
        };
    }

    private static String asString(Object v) {
        return v == null ? null : v.toString();
    }

    /** Spring Duration 简写（10s、3d）转 ISO-8601 后缀。 */
    private static String normalizeDuration(String raw) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(\\d+)(ms|s|m|h|d)").matcher(raw.trim());
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            String unit = switch (m.group(2)) {
                case "ms" -> "0." + String.format("%03d", n) + "S";
                case "s" -> n + "S";
                case "m" -> n + "M";
                case "h" -> n + "H";
                case "d" -> n * 24 + "H";
                default -> n + "S";
            };
            sb.append(unit);
        }
        return sb.length() > 0 ? sb.toString() : raw;
    }

    @Bean
    @ConditionalOnMissingBean
    public ModelRegistry modelRegistry(ProviderRegistry providers,
                                       org.springframework.core.env.Environment env) {
        ModelRegistry registry = new ModelRegistry();
        providers.all().forEach(registry::registerProvider);

        // provider 内嵌 models：字符串（别名=真实名）或对象（完整配置），继承 provider 级默认参数
        for (Map.Entry<String, Map<String, Object>> entry :
                ProviderConfigReader.readProviders(env).entrySet()) {
            String providerName = entry.getKey();
            {
                Map<String, Object> cfg = entry.getValue();
                Double providerTemperature = asDouble(cfg.get("temperature"));
                Integer providerMaxTokens = asInt(cfg.get("max-tokens"));
                Boolean providerThinking = asBoolean(cfg.get("thinking"));
                Object models = cfg.get("models");
                if (!(models instanceof List<?> modelList)) {
                    continue;
                }
                for (Object item : modelList) {
                    if (item instanceof String modelName) {
                        // 字符串形式：别名等于厂商真实模型名
                        registry.registerModel(ModelConfig.builder(modelName, providerName, modelName)
                                .temperature(providerTemperature)
                                .maxTokens(providerMaxTokens)
                                .thinking(providerThinking)
                                .build());
                    } else if (item instanceof Map<?, ?> modelCfgRaw) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> modelCfg = (Map<String, Object>) modelCfgRaw;
                        // type: fable/opus/sonnet/haiku —— 声明档位；未写 name 时 type 兼作别名
                        String typeRaw = asString(modelCfg.get("type"));
                        com.agent.model.ModelTier tier = typeRaw == null || typeRaw.isBlank()
                                ? null : com.agent.model.ModelTier.parse(typeRaw);
                        String alias = asString(modelCfg.get("name"));
                        if (alias == null && tier != null) {
                            alias = tier.name().toLowerCase(java.util.Locale.ROOT);
                        }
                        String modelName = asString(modelCfg.get("model-name"));
                        if (modelName != null && modelName.isBlank()) {
                            modelName = null;
                        }
                        if (tier != null && modelName == null) {
                            throw new IllegalArgumentException("provider[" + providerName + "] 的 "
                                    + alias + " 档位模型缺少 model-name");
                        }
                        if (alias == null || modelName == null) {
                            continue;
                        }
                        Integer memoryDb = modelCfg.get("memory") instanceof Map<?, ?> mem
                                ? asInt(((Map<?, ?>) mem).get("database")) : null;
                        Boolean modelThinking = asBoolean(modelCfg.get("thinking"));
                        Map<String, Object> extra = Map.of();
                        if (modelCfg.get("extra") instanceof Map<?, ?> ex && !ex.isEmpty()) {
                            Map<String, Object> copy = new java.util.LinkedHashMap<>();
                            ex.forEach((k, v) -> copy.put(String.valueOf(k), v));
                            extra = copy;
                        }
                        Boolean stream = modelCfg.get("stream") instanceof Boolean b ? b : Boolean.TRUE;
                        registry.registerModel(ModelConfig.builder(alias, providerName, modelName)
                                .temperature(asDouble(modelCfg.get("temperature")) != null
                                        ? asDouble(modelCfg.get("temperature")) : providerTemperature)
                                .maxTokens(asInt(modelCfg.get("max-tokens")) != null
                                        ? asInt(modelCfg.get("max-tokens")) : providerMaxTokens)
                                .stream(stream)
                                .thinking(modelThinking != null ? modelThinking : providerThinking)
                                .tier(tier)
                                .extra(extra)
                                .memoryDatabase(memoryDb)
                                .build());
                    }
                }
            }
        }

        // 档位校验：turn: true 的 provider 四档（fable/opus/sonnet/haiku）必须齐全，缺失启动即报
        registry.validateTiers();
        return registry;
    }

    /**
     * 合成默认模型引用：default-model 显式配置时按分离配置（或旧版 provider:别名 合并写法）解析；
     * 缺省时回落——开启 turn 的 provider 四档齐全，以 fable 档为默认模型（default-provider
     * 指向它，或未配 default-provider 而全局只有一个 turn 的 provider）。
     */
    static String effectiveDefaultRef(AgentProperties props, ModelRegistry registry) {
        String provider = props.getDefaultProvider();
        String model = props.getDefaultModel();
        if (model != null && !model.isBlank()) {
            if (provider == null || provider.isBlank()) {
                return model;   // 旧式 provider:别名 合并写法
            }
            if (model.indexOf(':') >= 0) {
                throw new IllegalStateException("default-provider 与 default-model 已分离配置，"
                        + "default-model 不应再带 provider 前缀: " + model);
            }
            return provider + ":" + model;
        }
        String turned = registry.tieredProvider().orElse(null);
        if (provider != null && !provider.isBlank()) {
            if (provider.equals(turned)) {
                return registry.resolveTier(com.agent.model.ModelTier.FABLE).ref();
            }
            throw new IllegalStateException("已配置 spring.agent.default-provider=" + provider
                    + "，但缺少 spring.agent.default-model（或在该 provider 开启 turn: true，默认用 fable 档）");
        }
        return turned != null ? registry.resolveTier(com.agent.model.ModelTier.FABLE).ref() : null;
    }

    /** 只认 true / false（大小写不敏感）；其余写法按未配置处理。 */
    private static Boolean asBoolean(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String str && !str.isBlank()) {
            String s = str.trim();
            if ("true".equalsIgnoreCase(s)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    /** 思考模式开关的参数形态：下划线 / 中划线写法均可；未识别直接报错并列出可选值。 */
    static com.agent.model.ThinkingParam thinkingParamOf(Object raw, String providerName) {
        if (raw == null || raw.toString().isBlank()) {
            return com.agent.model.ThinkingParam.ENABLE_THINKING;
        }
        String key = raw.toString().trim().toLowerCase(java.util.Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        for (com.agent.model.ThinkingParam param : com.agent.model.ThinkingParam.values()) {
            if (param.name().equals(key)) {
                return param;
            }
        }
        throw new IllegalArgumentException("provider[" + providerName + "] 的 thinking-param 无法识别: " + raw
                + "（可选: " + java.util.Arrays.toString(com.agent.model.ThinkingParam.values()) + "）");
    }

    private static Double asDouble(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof String str && !str.isBlank()) {
            try {
                return Double.parseDouble(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer asInt(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String str && !str.isBlank()) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 技能

    @Bean
    @ConditionalOnMissingBean
    public SkillManager skillManager() {
        return new DefaultSkillManager();
    }

    /**
     * 技能工具：启动时加载全部技能（宿主配置路径与 classpath 的 *.skill.md / SKILL.md、已注册技能），
     * 以 use_skill 工具及触发词/显式激活机制提供给模型。
     */
    @Bean
    @ConditionalOnMissingBean
    public SkillTool skillTool(AgentProperties props, SkillManager skillManager) {
        List<SkillTool.Document> documents = new ArrayList<>();
        // 1) 宿主配置的路径（文件或目录，目录下递归扫描 *.skill.md 与 SKILL.md）
        documents.addAll(loadHostSkillPaths(props.getSkills().getPaths()));
        // 2) 宿主 classpath 的 skills/**/*.skill.md 与 skills/**/SKILL.md（SDK 不内置任何 skill.md）
        documents.addAll(loadClasspathSkillDocs());
        // 3) 已注册技能（宿主 @Bean 或 SPI 注册）：include-registry=true 时同样提供给模型按语义调用
        SkillTool tool = new SkillTool(documents, props.getSkills().isIncludeRegistry() ? skillManager : null);
        if (!tool.isEmpty()) {
            log.info("已加载 {} 个技能：{}", Integer.valueOf(tool.skillIds().size()), tool.skillIds());
        }
        return tool;
    }

    /** 宿主 skill.md 路径加载：文件直读，目录递归扫描 *.skill.md 与 SKILL.md；缺失路径跳过。 */
    private List<SkillTool.Document> loadHostSkillPaths(List<String> paths) {
        List<SkillTool.Document> documents = new ArrayList<>();
        if (paths == null) {
            return documents;
        }
        for (String p : paths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            try {
                java.nio.file.Path path = java.nio.file.Path.of(p);
                if (!java.nio.file.Files.exists(path)) {
                    continue;
                }
                if (java.nio.file.Files.isDirectory(path)) {
                    try (var stream = java.nio.file.Files.walk(path, 4)) {
                        stream.filter(java.nio.file.Files::isRegularFile)
                                .filter(AgentAutoConfiguration::isSkillMarkdownFile)
                                .sorted()
                                .forEach(f -> readFileOrNull(f)
                                        .ifPresent(content -> addSkill(documents, f.getFileName().toString(),
                                                parentDirName(f), content)));
                    }
                } else {
                    readFileOrNull(path)
                            .ifPresent(content -> addSkill(documents, path.getFileName().toString(),
                                    parentDirName(path), content));
                }
            } catch (Exception e) {
                log.warn("skill.md 加载失败（跳过）: {} -> {}", p, e.getMessage());
            }
        }
        return documents;
    }

    private List<SkillTool.Document> loadClasspathSkillDocs() {
        List<SkillTool.Document> documents = new ArrayList<>();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        java.util.Set<String> seenUrls = new java.util.LinkedHashSet<>();
        String[] patterns = {
                "classpath*:skills/**/*.skill.md",
                "classpath*:skills/**/SKILL.md",
                "classpath*:skills/**/skill.md"
        };
        for (String pattern : patterns) {
            try {
                for (var res : resolver.getResources(pattern)) {
                    if (!res.isReadable()) {
                        continue;
                    }
                    String url = res.getURL().toString();
                    if (!seenUrls.add(url.toLowerCase(java.util.Locale.ROOT))) {
                        continue;
                    }
                    try (var in = res.getInputStream()) {
                        addSkill(documents, res.getFilename(), parentDirFromUrl(url),
                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception e) {
                log.debug("classpath 技能扫描失败（跳过）: {} -> {}", pattern, e.getMessage());
            }
        }
        return documents;
    }

    private static boolean isSkillMarkdownFile(java.nio.file.Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".skill.md") || "skill.md".equals(name);
    }

    private static String parentDirName(java.nio.file.Path file) {
        java.nio.file.Path parent = file.getParent();
        if (parent == null || parent.getFileName() == null) {
            return null;
        }
        String dir = parent.getFileName().toString();
        return "skills".equalsIgnoreCase(dir) ? null : dir;
    }

    private static String parentDirFromUrl(String url) {
        if (url == null) {
            return null;
        }
        String normalized = url.replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash <= 0) {
            return null;
        }
        int prevSlash = normalized.lastIndexOf('/', lastSlash - 1);
        if (prevSlash < 0) {
            return null;
        }
        String dir = normalized.substring(prevSlash + 1, lastSlash);
        return "skills".equalsIgnoreCase(dir) ? null : dir;
    }

    /** 读入一份 skill.md；空内容的文件不构成技能，跳过。 */
    private static void addSkill(List<SkillTool.Document> documents, String fileName,
                                 String fallbackId, String content) {
        SkillTool.Document document = SkillTool.Document.of(fileName, fallbackId, content);
        if (document != null) {
            documents.add(document);
        }
    }

    private java.util.Optional<String> readFileOrNull(java.nio.file.Path file) {
        try {
            return java.util.Optional.of(java.nio.file.Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return java.util.Optional.empty();
        }
    }

    // ------------------------------------------------------------ 向量化（RAG 前置）

    @Bean
    @ConditionalOnMissingBean(EmbeddingModel.class)
    @ConditionalOnProperty(prefix = "spring.agent.embedding", name = "model")
    public EmbeddingModel embeddingModel(AgentProperties props, NettyHttpClient http,
                                         ModelRegistry registry) {
        String providerName = props.getEmbedding().getProvider();
        Provider provider = registry.providers().require(providerName);
        EmbeddingConfig cfg = new EmbeddingConfig(providerName,
                props.getEmbedding().getModel(), props.getEmbedding().getDimensions());
        return "openai".equalsIgnoreCase(providerName)
                ? new OpenAIEmbeddingModel(http, provider, cfg)
                : new OllamaEmbeddingModel(http, provider, cfg);
    }

    // ------------------------------------------------------------ 门禁

    @Bean
    @ConditionalOnProperty(prefix = "spring.agent.gate", name = "human-gate", havingValue = "true")
    @ConditionalOnMissingBean
    public HumanizeInterceptor humanizeInterceptor(AgentProperties props) {
        return new HumanizeInterceptor(props.getGate().isHumanGate(), props.getGate().getModel());
    }

    // ------------------------------------------------------------ 通用拦截器

    @Bean
    @ConditionalOnMissingBean
    public LoggingInterceptor loggingInterceptor() {
        return new LoggingInterceptor();
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimitInterceptor rateLimitInterceptor(ResilienceManager resilience) {
        return new RateLimitInterceptor(resilience);
    }

    @Bean
    @ConditionalOnMissingBean
    public RetryInterceptor retryInterceptor(ResilienceManager resilience) {
        return new RetryInterceptor(resilience);
    }

    @Bean
    @ConditionalOnMissingBean
    public TimeoutInterceptor timeoutInterceptor(ResilienceManager resilience) {
        return new TimeoutInterceptor(resilience);
    }

    // ------------------------------------------------------------ 门面

    @Bean
    @ConditionalOnMissingBean
    public AgentHolder agentHolder() {
        return new AgentHolder();
    }

    /**
     * 工作流定义 Bean：prototype 作用域，每个 {@code @Autowired} 注入点获得独立实例，
     * 各自 start→…→end 定义互不影响：
     * <pre>{@code
     * @Autowired private AgentGraph agentGraph;   // 本类专属的空白图
     *
     * AgentGraph graph = agentGraph.start("question")
     *         .node("answer")
     *         .end("answer");
     * }</pre>
     */
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Scope("prototype")
    @ConditionalOnMissingBean(com.agent.workflow.AgentGraph.class)
    public com.agent.workflow.AgentGraph agentGraph(ObjectProvider<Agent> agents) {
        // 多 Agent 场景：遵循 Spring 规则——有 @Primary 用主 Bean；多个且无主 Bean 时给出指引
        Agent agent;
        try {
            agent = agents.getObject();
        } catch (org.springframework.beans.factory.NoUniqueBeanDefinitionException e) {
            throw new IllegalStateException(
                    "检测到多个 Agent Bean，无法决定 AgentGraph 绑定哪个：请在其中一个 Agent 上加 @Primary，"
                            + "或不用 @Autowired 注入，改为手动构造 new AgentGraph(指定的Agent)", e);
        }
        return new com.agent.workflow.AgentGraph(agent);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(Agent.class)
    public Agent agent(AgentProperties props, ModelRegistry modelRegistry,
                       NettyHttpClient nettyHttpClient, ResilienceManager resilience,
                       SkillManager skillManager, ObjectProvider<MemoryStore> memoryStores,
                       ObjectProvider<MemoryConsolidator> consolidators, ObjectProvider<RagStore> ragStores,
                       ObjectProvider<SkillTool> skillTool,
                       ObjectProvider<HumanizeInterceptor> humanize,
                       ObjectProvider<RateLimitInterceptor> rateLimit,
                       ObjectProvider<RetryInterceptor> retry,
                       ObjectProvider<TimeoutInterceptor> timeout,
                       ObjectProvider<LoggingInterceptor> logging,
                       ObjectProvider<Interceptor> customInterceptors,
                       ObjectProvider<Tool> toolBeans,
                       AnnotatedToolRegistry annotatedTools,
                       AgentHolder holder) {
        Agent.Builder builder = Agent.builder()
                .defaultModel(effectiveDefaultRef(props, modelRegistry))
                .modelRegistry(modelRegistry)
                .httpClient(nettyHttpClient)
                .resilienceManager(resilience)
                .skillManager(skillManager)
                // 注解工具：Bean 初始化顺序不确定，注册表经 toolSource 在首次对话时解析
                .toolSource(annotatedTools::all);

        // 记忆：enabled=false 完全关闭；默认开启（优先自定义 Bean，其次 Redis 默认实现）
        if (props.getMemory().isEnabled()) {
            MemoryStore memory = resolveStore(memoryStores, MemoryStore.class);
            if (memory == null) {
                log.warn("记忆已开启但未检测到 Redis（StringRedisTemplate）且无自定义 MemoryStore，记忆能力降级关闭");
            } else {
                builder.memoryStore(memory);
            }
        }
        // RAG：默认关闭；显式 rag.enabled=true 才启用（优先自定义 Bean，其次 Milvus 默认实现）
        if (props.getRag().isEnabled()) {
            RagStore rag = resolveStore(ragStores, RagStore.class);
            if (rag != null) {
                builder.ragStore(rag).ragTopK(props.getRag().getTopK());
            }
        }
        MemoryConsolidator consolidator = consolidators.getIfAvailable();
        if (consolidator != null) {
            builder.memoryConsolidator(consolidator);
        }

        List<Interceptor> interceptors = new ArrayList<>();
        logging.ifAvailable(interceptors::add);
        rateLimit.ifAvailable(interceptors::add);
        retry.ifAvailable(interceptors::add);
        timeout.ifAvailable(interceptors::add);
        humanize.ifAvailable(interceptors::add);
        // 宿主自定义拦截器：内置拦截器与技能工具已各自处理，这里只收其余的；
        // 同一个 Bean 只入链一次（内置拦截器也是 Interceptor Bean，不过滤会重复入链）
        customInterceptors.orderedStream()
                .filter(interceptor -> !(interceptor instanceof SkillTool))
                .filter(interceptor -> !interceptors.contains(interceptor))
                .forEach(interceptors::add);
        interceptors.forEach(builder::addInterceptor);

        // 声明式工具：自动收集所有 Tool Bean，无需 @PostConstruct 手动注册（技能工具单独处理）
        toolBeans.orderedStream().filter(tool -> !(tool instanceof SkillTool)).forEach(builder::tool);
        // 技能：启动时已全部加载；加载了技能才提供给模型（清单注入 + 模型按语义调用），没有技能时不占任何位置
        skillTool.ifAvailable(tool -> {
            if (!tool.isEmpty()) {
                builder.tool(tool).addInterceptor(tool);
            }
        });

        Agent agent = builder.build();
        holder.set(agent);
        return agent;
    }

    /** Bean 优先，其次 ServiceLoader 声明的实现。 */
    private <T> T resolveStore(ObjectProvider<T> provider, Class<T> type) {
        T fromBean = provider.getIfAvailable();
        if (fromBean != null) {
            return fromBean;
        }
        return ServiceLoader.load(type, type.getClassLoader()).findFirst().orElse(null);
    }

    // ------------------------------------------------------------ 可选依赖装配（嵌套类，类缺失时不加载）

    /**
     * 记忆装配：默认开启（memory.enabled=true）；宿主提供 StringRedisTemplate 时装配 Redis 三层记忆，
     * 设 memory.enabled=false 可显式关闭（即使已引入 Redis）。
     */
    @ConditionalOnClass(name = "org.springframework.data.redis.core.StringRedisTemplate")
    static class MemoryConfiguration {

        @Bean
        @ConditionalOnProperty(prefix = "spring.agent.memory", name = "enabled", havingValue = "true", matchIfMissing = true)
        @ConditionalOnBean(org.springframework.data.redis.core.StringRedisTemplate.class)
        @ConditionalOnMissingBean(MemoryStore.class)
        public DefaultMemoryStore memoryStore(AgentProperties props,
                                              org.springframework.data.redis.core.StringRedisTemplate template,
                                              ObjectProvider<org.springframework.data.redis.connection.RedisConnectionFactory> factories) {  
            return new DefaultMemoryStore(template, toMemoryConfig(props));
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnBean(DefaultMemoryStore.class)
        @ConditionalOnMissingBean
        public MemoryConsolidator memoryConsolidator(DefaultMemoryStore store, AgentProperties props,
                                                     AgentHolder holder) {
            // 整合浓缩优先走 haiku 档（未开启 turn 时回落默认模型，经 AgentHolder 延迟解引用打破装配期循环）
            return new MemoryConsolidator(store, toMemoryConfig(props),
                    transcripts -> holder.get().chat(
                                    "将对话整理为要点列表，每条一行：\n\n"
                                            + String.join("\n", transcripts),
                                    com.agent.model.ModelTier.HAIKU)
                            .write());
        }

        @Bean
        @ConditionalOnBean(MemoryStore.class)
        @ConditionalOnMissingBean
        public com.agent.pipeline.impl.MemoryInterceptor memoryInterceptor(
                MemoryStore store, ObjectProvider<MemoryConsolidator> consolidator) {
            return new com.agent.pipeline.impl.MemoryInterceptor(store, consolidator.getIfAvailable());
        }
    }

    /**
     * RAG 装配：默认关闭（rag.enabled=false）；显式设 rag.enabled=true 且引入 milvus-sdk、
     * 配置了 embedding 模型时启用 Milvus。
     */
    @ConditionalOnClass(name = "io.milvus.client.MilvusServiceClient")
    static class RagConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnProperty(prefix = "spring.agent.rag", name = "enabled", havingValue = "true")
        @ConditionalOnBean(EmbeddingModel.class)
        @ConditionalOnMissingBean(RagStore.class)
        public RagStore milvusRagStore(AgentProperties props, EmbeddingModel embedding) {
            AgentProperties.Rag.Milvus m = props.getRag().getMilvus();
            return new com.agent.rag.MilvusRagStore(new com.agent.rag.RagConfig(
                    props.getRag().getType(), m.getHost(), m.getPort(), m.getCollection(),
                    props.getRag().getTopK(), m.getPool().getMaxSize(),
                    m.getPool().getAcquireTimeoutMs()), embedding);
        }
    }

    static MemoryConfig toMemoryConfig(AgentProperties props) {
        AgentProperties.Memory m = props.getMemory();
        return MemoryConfig.builder()
                .database(m.getDatabase())
                .reverseOptimize(m.isReverseOptimize())
                .consolidationMinRounds(m.getConsolidation().getMinRounds())
                .cacheTtl(m.getCache().getTtl())
                .cacheMaxSizeBytes(m.getCache().getMaxSize().toBytes())
                .temporaryTtl(m.getTemporary().getTtl())
                .shortTermTtl(m.getShortTerm().getTtl())
                .build();
    }
}
